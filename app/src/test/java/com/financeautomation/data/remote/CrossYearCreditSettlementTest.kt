package com.financeautomation.data.remote

import com.financeautomation.core.constants.SheetSchemaConstants
import com.financeautomation.core.model.Result
import com.financeautomation.core.utils.DateSerialUtils
import com.financeautomation.data.local.entity.SyncQueueEntity
import com.financeautomation.data.local.entity.TransactionEntity
import com.financeautomation.domain.model.AccountingPlan
import com.financeautomation.domain.model.CellEdit
import com.financeautomation.domain.model.LedgerDebit
import com.financeautomation.domain.model.LogCreditRequest
import com.financeautomation.domain.model.NewRow
import com.financeautomation.domain.model.SettledRef
import com.financeautomation.domain.model.TableType
import com.financeautomation.domain.usecase.StoredPlanReplay
import com.financeautomation.testutil.InMemoryInflowDao
import com.financeautomation.testutil.InMemoryLineageDao
import com.financeautomation.testutil.InMemoryPayableDao
import com.financeautomation.testutil.InMemoryQueueDao
import com.financeautomation.testutil.InMemoryTransactionDao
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
import java.net.URLDecoder

/**
 * Proves Task A1: A December settlement from a friend syncing after year carry
 * settles the proven carried copy in the next year's workbook, keeps Room in step
 * in both workbooks, retries when lookup or read fails, and replays cleanly on lost reply.
 */
class CrossYearCreditSettlementTest {

    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    private class SheetRecorder {
        val requests = mutableListOf<String>()
        val writes = mutableListOf<String>()
        val appends = mutableListOf<String>()
    }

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

    private fun LedgerDebitRow.toDomain(tab: String) = LedgerDebit(
        tab = tab, row = rowNumber, uuid = uuid, dateSerial = dateSerial, timeSerial = timeSerial,
        account = account, item = description, tripTag = tripTag, category = category,
        total = totalAmount, companions = companions, myShare = myShare, owed = owedToMe, status = status
    )

    @Test
    fun decemberCreditSettlesProvenCarriedDebitInNextYearWorkbook() = runBlocking {
        val recorder = SheetRecorder()

        val decTimestamp = java.time.Instant.parse("2026-12-25T12:00:00Z").toEpochMilli()
        val decSerial = DateSerialUtils.toDateSerial(decTimestamp)
        val decDebit = rowToDebitRow("Dec26", 4, "txn_dec_1", "Dinner", "Riya", 500.0, 500.0, "Carried Fwd", dateSerial = decSerial)
        val janCarriedDebit = rowToDebitRow("Jan27", 4, "txn_jan_1", "[Carried from Dec26] Dinner", "Riya", 500.0, 500.0, "Pending", dateSerial = decSerial)

        val snapshot2026 = LedgerWorkbookSnapshot(
            spreadsheetId = "sheet_2026",
            monthTabs = listOf(
                MonthTabSnapshot("Dec26", 1, listOf(decDebit), emptyList(), emptyList())
            ),
            isComplete = true
        )

        val snapshot2027 = LedgerWorkbookSnapshot(
            spreadsheetId = "sheet_2027",
            monthTabs = listOf(
                MonthTabSnapshot("Jan27", 2, listOf(janCarriedDebit), emptyList(), emptyList())
            ),
            isComplete = true
        )

        val interceptor = Interceptor { chain ->
            val req = chain.request()
            val url = URLDecoder.decode(req.url.toString(), "UTF-8")
            recorder.requests.add("${req.method} $url")
            val body = when {
                req.method == "POST" && url.contains("values:batchUpdate") -> {
                    val buffer = okio.Buffer()
                    req.body?.writeTo(buffer)
                    recorder.writes.add(buffer.readUtf8())
                    "{}"
                }
                (req.method == "POST" || req.method == "PUT") && (url.contains(":append") || url.contains("/values/")) -> {
                    val buffer = okio.Buffer()
                    req.body?.writeTo(buffer)
                    recorder.appends.add(buffer.readUtf8())
                    "{}"
                }
                url.contains("!${SheetSchemaConstants.COL_LETTER_INFLOW_UUID}4:${SheetSchemaConstants.COL_LETTER_INFLOW_UUID}") -> {
                    """{"values":[]}"""
                }
                url.contains("!${SheetSchemaConstants.COL_LETTER_DEBIT_UUID}4:${SheetSchemaConstants.COL_LETTER_DEBIT_UUID}") -> {
                    """{"values":[["txn_jan_1"]]}"""
                }
                else -> "{}"
            }
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(body.toResponseBody(jsonMedia))
                .build()
        }

        val client = object : GoogleSheetsClient(OkHttpClient.Builder().addInterceptor(interceptor).build()) {
            override suspend fun readLedgerSnapshot(
                spreadsheetId: String,
                tabFilter: ((String) -> Boolean)?
            ): Result<LedgerWorkbookSnapshot> {
                return if (spreadsheetId == "sheet_2027") Result.Success(snapshot2027)
                else Result.Success(snapshot2026)
            }

            override suspend fun getSheetTabsWithIds(spreadsheetId: String): Result<Map<String, Int>> {
                return if (spreadsheetId == "sheet_2027") Result.Success(mapOf("Jan27" to 2))
                else Result.Success(mapOf("Dec26" to 1))
            }

            override suspend fun ensureMonthTabReady(spreadsheetId: String, tabName: String): Result<Unit> {
                return Result.Success(Unit)
            }
        }

        val tDao = InMemoryTransactionDao()
        val qDao = InMemoryQueueDao()
        val iDao = InMemoryInflowDao()
        val lDao = InMemoryLineageDao()
        val pDao = InMemoryPayableDao()

        // Room has the December transaction as Pending before sync, and the Jan carried row
        tDao.insert(
            TransactionEntity(
                id = "txn_dec_1",
                timestamp = decTimestamp,
                dateSerial = decSerial,
                timeSerial = 0.5,
                totalAmount = 500.0,
                myShare = 0.0,
                owedToMe = 500.0,
                status = "Pending",
                merchant = "Dinner",
                category = "Other",
                account = "Cash",
                companions = "Riya"
            )
        )
        tDao.insert(
            TransactionEntity(
                id = "txn_jan_1",
                timestamp = decTimestamp,
                dateSerial = decSerial,
                timeSerial = 0.5,
                totalAmount = 500.0,
                myShare = 0.0,
                owedToMe = 500.0,
                status = "Pending",
                merchant = "[Carried from Dec26] Dinner",
                category = "Other",
                account = "Cash",
                companions = "Riya"
            )
        )

        val executor = AccountingSyncExecutor(
            googleSheetsClient = client,
            googleDriveClient = GoogleDriveClient(OkHttpClient(), object : TokenProvider {
                override fun getAccessToken() = "t"
                override fun refreshAccessToken() = "t"
            }),
            syncQueueDao = qDao,
            lineageDao = lDao,
            transactionDao = tDao,
            inflowDao = iDao,
            payableDao = pDao,
            nextWorkbookIdProvider = { year -> if (year == 2027) "sheet_2027" else null }
        )

        val creditReq = LogCreditRequest(
            requestId = "credit_txn_1",
            settler = "Riya",
            amount = 500.0,
            account = "Cash",
            inflowType = "Settlement",
            reason = "Dinner payback",
            timestamp = decTimestamp, // Dec 2026
            explicitRefs = emptyList()
        )
        val queueItem = SyncQueueEntity(
            id = 1L,
            transactionId = "credit_txn_1",
            operationType = "LOG_CREDIT",
            payloadJson = AccountingRequestJsonAdapter.creditRequestToJson(creditReq)
        )
        qDao.insert(queueItem)

        val result = executor.executeLogCredit(queueItem, "sheet_2026", "Dec26")
        assertTrue("executeLogCredit must succeed: $result", result is Result.Success)

        // Verify sheet writes targeted Jan27 in sheet_2027
        assertTrue("A batch update must have been written. Requests: ${recorder.requests}", recorder.writes.isNotEmpty())
        assertTrue("Must update Jan27 status to Settled. Writes: ${recorder.writes}", recorder.writes.any { it.contains("Settled") })

        // Verify Inflow was appended to Dec26 of sheet_2026 (Item 4: income stays in old year)
        assertTrue("Inflow must be written to Dec26", recorder.writes.any { it.contains("credit_txn_1") && it.contains("Dec26") })
        val sheet2026Batch = recorder.requests.filter { it.contains("sheet_2026") && it.contains("values:batchUpdate") }
        assertTrue("Inflow batch update must target sheet_2026", sheet2026Batch.isNotEmpty())

        // Verify Room: 2026 txn marked Carried Fwd, 2027 txn marked Settled
        val localDec = tDao.getById("txn_dec_1")
        assertEquals("Carried Fwd", localDec?.status)

        val localJan = tDao.getById("txn_jan_1")
        assertEquals("Settled", localJan?.status)
        assertEquals(0.0, localJan?.owedToMe ?: -1.0, 0.001)

        // Plan in queue item must have stored workbookId = sheet_2027
        val updatedItem = qDao.getById(1L)
        assertTrue(updatedItem?.planJson?.contains("sheet_2027") == true)
    }

    @Test
    fun decemberCreditRetriesWhenNextWorkbookLookupThrows() = runBlocking {
        val decDebit = rowToDebitRow("Dec26", 4, "txn_dec_1", "Dinner", "Riya", 500.0, 500.0, "Carried Fwd")
        val snapshot2026 = LedgerWorkbookSnapshot(
            spreadsheetId = "sheet_2026",
            monthTabs = listOf(MonthTabSnapshot("Dec26", 1, listOf(decDebit), emptyList(), emptyList())),
            isComplete = true
        )
        val client = object : GoogleSheetsClient(OkHttpClient()) {
            override suspend fun readLedgerSnapshot(
                spreadsheetId: String,
                tabFilter: ((String) -> Boolean)?
            ): Result<LedgerWorkbookSnapshot> = Result.Success(snapshot2026)
        }

        val qDao = InMemoryQueueDao()
        val executor = AccountingSyncExecutor(
            googleSheetsClient = client,
            googleDriveClient = GoogleDriveClient(OkHttpClient(), object : TokenProvider {
                override fun getAccessToken() = "t"
                override fun refreshAccessToken() = "t"
            }),
            syncQueueDao = qDao,
            lineageDao = InMemoryLineageDao(),
            transactionDao = InMemoryTransactionDao(),
            nextWorkbookIdProvider = { throw IOException("Drive lookup timed out") }
        )

        val creditReq = LogCreditRequest(
            requestId = "credit_txn_2",
            settler = "Riya", amount = 500.0, account = "Cash", inflowType = "Settlement",
            reason = "Dinner payback", timestamp = 1735120000000L, explicitRefs = emptyList()
        )
        val queueItem = SyncQueueEntity(
            id = 2L, transactionId = "credit_txn_2", operationType = "LOG_CREDIT",
            payloadJson = AccountingRequestJsonAdapter.creditRequestToJson(creditReq)
        )
        qDao.insert(queueItem)

        val result = executor.executeLogCredit(queueItem, "sheet_2026", "Dec26")
        assertTrue("Must return Result.Error to trigger retry", result is Result.Error)
        assertTrue((result as Result.Error).exception is IOException)
    }

    @Test
    fun decemberCreditRetriesWhenNextWorkbookReadIsIncomplete() = runBlocking {
        val decDebit = rowToDebitRow("Dec26", 4, "txn_dec_1", "Dinner", "Riya", 500.0, 500.0, "Carried Fwd")
        val snapshot2026 = LedgerWorkbookSnapshot(
            spreadsheetId = "sheet_2026",
            monthTabs = listOf(MonthTabSnapshot("Dec26", 1, listOf(decDebit), emptyList(), emptyList())),
            isComplete = true
        )
        val incompleteSnapshot2027 = LedgerWorkbookSnapshot(
            spreadsheetId = "sheet_2027",
            monthTabs = emptyList(),
            isComplete = false
        )
        val client = object : GoogleSheetsClient(OkHttpClient()) {
            override suspend fun readLedgerSnapshot(
                spreadsheetId: String,
                tabFilter: ((String) -> Boolean)?
            ): Result<LedgerWorkbookSnapshot> {
                return if (spreadsheetId == "sheet_2027") Result.Success(incompleteSnapshot2027)
                else Result.Success(snapshot2026)
            }
        }

        val qDao = InMemoryQueueDao()
        val executor = AccountingSyncExecutor(
            googleSheetsClient = client,
            googleDriveClient = GoogleDriveClient(OkHttpClient(), object : TokenProvider {
                override fun getAccessToken() = "t"
                override fun refreshAccessToken() = "t"
            }),
            syncQueueDao = qDao,
            lineageDao = InMemoryLineageDao(),
            transactionDao = InMemoryTransactionDao(),
            nextWorkbookIdProvider = { "sheet_2027" }
        )

        val creditReq = LogCreditRequest(
            requestId = "credit_txn_3",
            settler = "Riya", amount = 500.0, account = "Cash", inflowType = "Settlement",
            reason = "Dinner payback", timestamp = 1735120000000L, explicitRefs = emptyList()
        )
        val queueItem = SyncQueueEntity(
            id = 3L, transactionId = "credit_txn_3", operationType = "LOG_CREDIT",
            payloadJson = AccountingRequestJsonAdapter.creditRequestToJson(creditReq)
        )
        qDao.insert(queueItem)

        val result = executor.executeLogCredit(queueItem, "sheet_2026", "Dec26")
        assertTrue("Must return Result.Error for incomplete snapshot", result is Result.Error)
    }

    @Test
    fun decemberCreditLostReplyReplaysWithoutDuplicateWrites() = runBlocking {
        val janSettledDebit = rowToDebitRow("Jan27", 4, "txn_jan_1", "[Carried from Dec26] Dinner", "Riya", 500.0, 0.0, "Settled")
        val janInflow = LedgerInflowRow(
            rowNumber = 4, dateSerial = 46380, timeSerial = 0.5, account = "Cash",
            inflowType = "Settlement", sender = "Riya", reason = "Dinner payback", amountReceived = 500.0,
            linkedDebits = "Jan27!Row4", uuid = "credit_txn_4"
        )
        val snapshot2027 = LedgerWorkbookSnapshot(
            spreadsheetId = "sheet_2027",
            monthTabs = listOf(
                MonthTabSnapshot("Jan27", 2, listOf(janSettledDebit), emptyList(), listOf(janInflow))
            ),
            isComplete = true
        )

        var writeCalls = 0
        var appendCalls = 0
        val interceptor = Interceptor { chain ->
            val req = chain.request()
            if (req.method == "POST" && req.url.toString().contains("values:batchUpdate")) writeCalls++
            if (req.method == "POST" && req.url.toString().contains(":append")) appendCalls++
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body("{}".toResponseBody(jsonMedia))
                .build()
        }

        val client = object : GoogleSheetsClient(OkHttpClient.Builder().addInterceptor(interceptor).build()) {
            override suspend fun readLedgerSnapshot(
                spreadsheetId: String,
                tabFilter: ((String) -> Boolean)?
            ): Result<LedgerWorkbookSnapshot> = Result.Success(snapshot2027)
        }

        val tDao = InMemoryTransactionDao()
        val qDao = InMemoryQueueDao()
        tDao.insert(
            TransactionEntity(
                id = "txn_jan_1", timestamp = 1735100000000L, dateSerial = 46380, timeSerial = 0.5,
                totalAmount = 500.0, myShare = 0.0, owedToMe = 500.0, status = "Pending",
                merchant = "[Carried from Dec26] Dinner", category = "Other", account = "Cash", companions = "Riya"
            )
        )

        // Stored plan targeting sheet_2027 from earlier attempt whose reply was lost
        val storedPlanJson = """
            {
              "edits": [
                {"tab": "Jan27", "row": 4, "column": "J", "value": 0.0, "uuid": "txn_jan_1"},
                {"tab": "Jan27", "row": 4, "column": "K", "value": "Settled", "uuid": "txn_jan_1"}
              ],
              "appends": [
                {
                  "table": "INFLOW",
                  "tab": "Jan27",
                  "uuid": "credit_txn_4",
                  "cells": [46380, 0.5, "Cash", "Settlement", "Dinner payback", 500.0, "Jan27!Row4"]
                }
              ],
              "settled": [
                {"tab": "Jan27", "row": 4, "uuid": "txn_jan_1", "amount": 500.0, "remaining": 0.0}
              ],
              "workbookId": "sheet_2027"
            }
        """.trimIndent()

        val queueItem = SyncQueueEntity(
            id = 4L,
            transactionId = "credit_txn_4",
            operationType = "LOG_CREDIT",
            payloadJson = "{}",
            planJson = storedPlanJson
        )
        qDao.insert(queueItem)

        val executor = AccountingSyncExecutor(
            googleSheetsClient = client,
            googleDriveClient = GoogleDriveClient(OkHttpClient(), object : TokenProvider {
                override fun getAccessToken() = "t"
                override fun refreshAccessToken() = "t"
            }),
            syncQueueDao = qDao,
            lineageDao = InMemoryLineageDao(),
            transactionDao = tDao
        )

        val result = executor.executeLogCredit(queueItem, "sheet_2026", "Dec26")
        assertTrue("Replay must succeed: $result", result is Result.Success)

        // No new writes or appends since sheet already has the changes
        assertEquals("Must not write duplicate edits", 0, writeCalls)
        assertEquals("Must not append duplicate rows", 0, appendCalls)

        // Room updated to Settled
        assertEquals("Settled", tDao.getById("txn_jan_1")?.status)
    }

    @Test
    fun decemberCreditKeepsInflowInOldYearWorkbookAndMonthTab() = runBlocking {
        val recorder = SheetRecorder()

        val decTimestamp = java.time.Instant.parse("2026-12-25T12:00:00Z").toEpochMilli()
        val decSerial = DateSerialUtils.toDateSerial(decTimestamp)
        val decDebit = rowToDebitRow("Dec26", 4, "txn_dec_1", "Dinner", "Riya", 500.0, 500.0, "Carried Fwd", dateSerial = decSerial)
        val janCarriedDebit = rowToDebitRow("Jan27", 4, "txn_jan_1", "[Carried from Dec26] Dinner", "Riya", 500.0, 500.0, "Pending", dateSerial = decSerial)

        val snapshot2026 = LedgerWorkbookSnapshot(
            spreadsheetId = "sheet_2026",
            monthTabs = listOf(
                MonthTabSnapshot("Dec26", 1, listOf(decDebit), emptyList(), emptyList())
            ),
            isComplete = true
        )

        val snapshot2027 = LedgerWorkbookSnapshot(
            spreadsheetId = "sheet_2027",
            monthTabs = listOf(
                MonthTabSnapshot("Jan27", 2, listOf(janCarriedDebit), emptyList(), emptyList())
            ),
            isComplete = true
        )

        val interceptor = Interceptor { chain ->
            val req = chain.request()
            val url = URLDecoder.decode(req.url.toString(), "UTF-8")
            recorder.requests.add("${req.method} $url")
            val body = when {
                req.method == "POST" && url.contains("values:batchUpdate") -> {
                    val buffer = okio.Buffer()
                    req.body?.writeTo(buffer)
                    recorder.writes.add(buffer.readUtf8())
                    "{}"
                }
                (req.method == "POST" || req.method == "PUT") && (url.contains(":append") || url.contains("/values/")) -> {
                    val buffer = okio.Buffer()
                    req.body?.writeTo(buffer)
                    recorder.appends.add(buffer.readUtf8())
                    "{}"
                }
                url.contains("!${SheetSchemaConstants.COL_LETTER_INFLOW_UUID}4:${SheetSchemaConstants.COL_LETTER_INFLOW_UUID}") -> {
                    """{"values":[]}"""
                }
                url.contains("!${SheetSchemaConstants.COL_LETTER_DEBIT_UUID}4:${SheetSchemaConstants.COL_LETTER_DEBIT_UUID}") -> {
                    """{"values":[["txn_jan_1"]]}"""
                }
                else -> "{}"
            }
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(body.toResponseBody(jsonMedia))
                .build()
        }

        val client = object : GoogleSheetsClient(OkHttpClient.Builder().addInterceptor(interceptor).build()) {
            override suspend fun readLedgerSnapshot(
                spreadsheetId: String,
                tabFilter: ((String) -> Boolean)?
            ): Result<LedgerWorkbookSnapshot> {
                return if (spreadsheetId == "sheet_2027") Result.Success(snapshot2027)
                else Result.Success(snapshot2026)
            }

            override suspend fun getSheetTabsWithIds(spreadsheetId: String): Result<Map<String, Int>> {
                return if (spreadsheetId == "sheet_2027") Result.Success(mapOf("Jan27" to 2))
                else Result.Success(mapOf("Dec26" to 1))
            }

            override suspend fun ensureMonthTabReady(spreadsheetId: String, tabName: String): Result<Unit> {
                return Result.Success(Unit)
            }
        }

        val tDao = InMemoryTransactionDao()
        val qDao = InMemoryQueueDao()
        val iDao = InMemoryInflowDao()
        val lDao = InMemoryLineageDao()
        val pDao = InMemoryPayableDao()

        tDao.insert(
            TransactionEntity(
                id = "txn_dec_1", timestamp = decTimestamp, dateSerial = decSerial, timeSerial = 0.5,
                totalAmount = 500.0, myShare = 0.0, owedToMe = 500.0, status = "Pending",
                merchant = "Dinner", category = "Other", account = "Cash", companions = "Riya"
            )
        )
        tDao.insert(
            TransactionEntity(
                id = "txn_jan_1", timestamp = decTimestamp, dateSerial = decSerial, timeSerial = 0.5,
                totalAmount = 500.0, myShare = 0.0, owedToMe = 500.0, status = "Pending",
                merchant = "[Carried from Dec26] Dinner", category = "Other", account = "Cash", companions = "Riya"
            )
        )

        val executor = AccountingSyncExecutor(
            googleSheetsClient = client,
            googleDriveClient = GoogleDriveClient(OkHttpClient(), object : TokenProvider {
                override fun getAccessToken() = "t"
                override fun refreshAccessToken() = "t"
            }),
            syncQueueDao = qDao,
            lineageDao = lDao,
            transactionDao = tDao,
            inflowDao = iDao,
            payableDao = pDao,
            nextWorkbookIdProvider = { year -> if (year == 2027) "sheet_2027" else null }
        )

        val creditReq = LogCreditRequest(
            requestId = "credit_txn_stay",
            settler = "Riya",
            amount = 500.0,
            account = "Cash",
            inflowType = "Settlement",
            reason = "Dinner payback",
            timestamp = decTimestamp,
            explicitRefs = emptyList()
        )
        val queueItem = SyncQueueEntity(
            id = 501L,
            transactionId = "credit_txn_stay",
            operationType = "LOG_CREDIT",
            payloadJson = AccountingRequestJsonAdapter.creditRequestToJson(creditReq)
        )
        qDao.insert(queueItem)

        val result = executor.executeLogCredit(queueItem, "sheet_2026", "Dec26")
        assertTrue("executeLogCredit must succeed: $result", result is Result.Success)

        // Assert workbook id and tab of the inflow append:
        // Must append to sheet_2026 in Dec26 (not sheet_2027 or Jan27)
        assertTrue("Inflow must be written to Dec26 of sheet_2026", recorder.writes.any { it.contains("credit_txn_stay") && it.contains("Dec26") })
        val sheet2026Batch = recorder.requests.firstOrNull { it.contains("sheet_2026") && it.contains("values:batchUpdate") }
        assertNotNull("Inflow append must target sheet_2026", sheet2026Batch)

        // And debt edit went to sheet_2027
        val batchUpdate2027 = recorder.requests.firstOrNull { it.contains("sheet_2027") && it.contains("values:batchUpdate") }
        assertNotNull("Batch update to sheet_2027 must be sent", batchUpdate2027)
        assertTrue("Debt edit must target sheet_2027", batchUpdate2027!!.contains("sheet_2027"))
    }

    @Test
    fun decemberCreditPlansOnceOverOpenOldYearDebtsAndCarriedDebtsOldestFirstWithoutExcess() = runBlocking {
        val recorder = SheetRecorder()

        val decTimestamp = java.time.Instant.parse("2026-12-25T12:00:00Z").toEpochMilli()
        val decSerialOlder = 46370 // Dec 5 2026
        val decSerialNewer = 46380 // Dec 15 2026

        // Debt 1: Carried debt (older date Dec 5), carried to Jan 2027, owed 500
        val decDebitCarried = rowToDebitRow("Dec26", 4, "txn_dec_carried", "Groceries", "Riya", 500.0, 500.0, "Carried Fwd", dateSerial = decSerialOlder)
        val janCarriedCopy = rowToDebitRow("Jan27", 4, "txn_jan_copy", "[Carried from Dec26] Groceries", "Riya", 500.0, 500.0, "Pending", dateSerial = decSerialOlder)

        // Debt 2: Open old year debt (newer date Dec 15), NOT carried, still Pending in Dec 2026, owed 300
        val decDebitOpen = rowToDebitRow("Dec26", 5, "txn_dec_open", "Lunch", "Riya", 300.0, 300.0, "Pending", dateSerial = decSerialNewer)

        val snapshot2026 = LedgerWorkbookSnapshot(
            spreadsheetId = "sheet_2026",
            monthTabs = listOf(
                MonthTabSnapshot("Dec26", 1, listOf(decDebitCarried, decDebitOpen), emptyList(), emptyList())
            ),
            isComplete = true
        )

        val snapshot2027 = LedgerWorkbookSnapshot(
            spreadsheetId = "sheet_2027",
            monthTabs = listOf(
                MonthTabSnapshot("Jan27", 2, listOf(janCarriedCopy), emptyList(), emptyList())
            ),
            isComplete = true
        )

        val interceptor = Interceptor { chain ->
            val req = chain.request()
            val url = URLDecoder.decode(req.url.toString(), "UTF-8")
            recorder.requests.add("${req.method} $url")
            val body = when {
                req.method == "POST" && url.contains("values:batchUpdate") -> {
                    val buffer = okio.Buffer()
                    req.body?.writeTo(buffer)
                    recorder.writes.add(buffer.readUtf8())
                    "{}"
                }
                (req.method == "POST" || req.method == "PUT") && (url.contains(":append") || url.contains("/values/")) -> {
                    val buffer = okio.Buffer()
                    req.body?.writeTo(buffer)
                    recorder.appends.add(buffer.readUtf8())
                    "{}"
                }
                url.contains("!${SheetSchemaConstants.COL_LETTER_INFLOW_UUID}4:${SheetSchemaConstants.COL_LETTER_INFLOW_UUID}") -> {
                    """{"values":[]}"""
                }
                url.contains("!${SheetSchemaConstants.COL_LETTER_DEBIT_UUID}4:${SheetSchemaConstants.COL_LETTER_DEBIT_UUID}") -> {
                    """{"values":[["txn_jan_copy"], ["txn_dec_open"]]}"""
                }
                else -> "{}"
            }
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(body.toResponseBody(jsonMedia))
                .build()
        }

        val client = object : GoogleSheetsClient(OkHttpClient.Builder().addInterceptor(interceptor).build()) {
            override suspend fun readLedgerSnapshot(
                spreadsheetId: String,
                tabFilter: ((String) -> Boolean)?
            ): Result<LedgerWorkbookSnapshot> {
                return if (spreadsheetId == "sheet_2027") Result.Success(snapshot2027)
                else Result.Success(snapshot2026)
            }

            override suspend fun getSheetTabsWithIds(spreadsheetId: String): Result<Map<String, Int>> {
                return if (spreadsheetId == "sheet_2027") Result.Success(mapOf("Jan27" to 2))
                else Result.Success(mapOf("Dec26" to 1))
            }

            override suspend fun ensureMonthTabReady(spreadsheetId: String, tabName: String): Result<Unit> {
                return Result.Success(Unit)
            }
        }

        val tDao = InMemoryTransactionDao()
        val qDao = InMemoryQueueDao()
        val iDao = InMemoryInflowDao()
        val lDao = InMemoryLineageDao()
        val pDao = InMemoryPayableDao()

        tDao.insert(
            TransactionEntity(
                id = "txn_dec_carried", timestamp = decTimestamp, dateSerial = decSerialOlder, timeSerial = 0.5,
                totalAmount = 500.0, myShare = 0.0, owedToMe = 500.0, status = "Pending",
                merchant = "Groceries", category = "Other", account = "Cash", companions = "Riya"
            )
        )
        tDao.insert(
            TransactionEntity(
                id = "txn_jan_copy", timestamp = decTimestamp, dateSerial = decSerialOlder, timeSerial = 0.5,
                totalAmount = 500.0, myShare = 0.0, owedToMe = 500.0, status = "Pending",
                merchant = "[Carried from Dec26] Groceries", category = "Other", account = "Cash", companions = "Riya"
            )
        )
        tDao.insert(
            TransactionEntity(
                id = "txn_dec_open", timestamp = decTimestamp, dateSerial = decSerialNewer, timeSerial = 0.5,
                totalAmount = 300.0, myShare = 0.0, owedToMe = 300.0, status = "Pending",
                merchant = "Lunch", category = "Other", account = "Cash", companions = "Riya"
            )
        )

        val executor = AccountingSyncExecutor(
            googleSheetsClient = client,
            googleDriveClient = GoogleDriveClient(OkHttpClient(), object : TokenProvider {
                override fun getAccessToken() = "t"
                override fun refreshAccessToken() = "t"
            }),
            syncQueueDao = qDao,
            lineageDao = lDao,
            transactionDao = tDao,
            inflowDao = iDao,
            payableDao = pDao,
            nextWorkbookIdProvider = { year -> if (year == 2027) "sheet_2027" else null }
        )

        // Payment: 600.0.
        // Oldest is txn_jan_copy (500.0) -> fully settled (owed 0.0).
        // Next is txn_dec_open (300.0) -> partially settled by 100.0 (owed 200.0 remaining).
        // Total settled = 600.0. Excess = 0.0. NO excess exists while txn_dec_open is open!
        val creditReq = LogCreditRequest(
            requestId = "credit_txn_combined",
            settler = "Riya",
            amount = 600.0,
            account = "Cash",
            inflowType = "Settlement",
            reason = "Combined settlement",
            timestamp = decTimestamp,
            explicitRefs = emptyList()
        )
        val queueItem = SyncQueueEntity(
            id = 502L,
            transactionId = "credit_txn_combined",
            operationType = "LOG_CREDIT",
            payloadJson = AccountingRequestJsonAdapter.creditRequestToJson(creditReq)
        )
        qDao.insert(queueItem)

        val result = executor.executeLogCredit(queueItem, "sheet_2026", "Dec26")
        assertTrue("executeLogCredit must succeed: $result", result is Result.Success)

        // Check Room amounts
        val janEntity = tDao.getById("txn_jan_copy")
        assertEquals("Settled", janEntity?.status)
        assertEquals(0.0, janEntity?.owedToMe ?: -1.0, 0.001)

        val decOpenEntity = tDao.getById("txn_dec_open")
        assertEquals("Pending", decOpenEntity?.status)
        assertEquals(200.0, decOpenEntity?.owedToMe ?: -1.0, 0.001)

        // Check that NO excess payable row was appended anywhere
        val payAppends = recorder.appends.filter { it.contains("Excess settlement credit") }
        assertTrue("No excess payable row may be created while open debt remains", payAppends.isEmpty())

        // Check plan in queue item has excess == 0.0
        val plan = AccountingPlanJsonAdapter.fromJson(qDao.getById(502L)!!.planJson!!)
        assertEquals(0.0, plan.excess, 0.001)
    }

    @Test
    fun twoWorkbookCreditFirstCallSucceedsSecondFailsThenRetry() = runBlocking {
        val decTimestamp = java.time.Instant.parse("2026-12-25T12:00:00Z").toEpochMilli()
        val decSerial = DateSerialUtils.toDateSerial(decTimestamp)
        val decDebit = rowToDebitRow("Dec26", 4, "txn_dec_1", "Dinner", "Riya", 500.0, 500.0, "Carried Fwd", dateSerial = decSerial)
        val janCarriedDebit = rowToDebitRow("Jan27", 4, "txn_jan_1", "[Carried from Dec26] Dinner", "Riya", 500.0, 500.0, "Pending", dateSerial = decSerial)

        val inflowRow = LedgerInflowRow(
            rowNumber = 4, dateSerial = decSerial, timeSerial = 0.5, account = "Cash",
            inflowType = "Settlement", sender = "Riya", reason = "Dinner payback", amountReceived = 500.0,
            linkedDebits = "Jan27!Row4", uuid = "credit_two_wb_1"
        )

        var sheet2026HasInflow = false
        var sheet2027Settled = false
        var failSheet2027 = true

        var sheet2026WriteCalls = 0
        var sheet2027WriteCalls = 0

        val interceptor = Interceptor { chain ->
            val req = chain.request()
            val url = URLDecoder.decode(req.url.toString(), "UTF-8")
            when {
                url.contains("sheet_2026") && req.method == "POST" && url.contains("values:batchUpdate") -> {
                    sheet2026WriteCalls++
                    sheet2026HasInflow = true
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body("{}".toResponseBody(jsonMedia)).build()
                }
                url.contains("sheet_2027") && req.method == "POST" && url.contains("values:batchUpdate") -> {
                    sheet2027WriteCalls++
                    if (failSheet2027) {
                        throw IOException("Connection dropped writing sheet_2027")
                    } else {
                        sheet2027Settled = true
                        Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                            .body("{}".toResponseBody(jsonMedia)).build()
                    }
                }
                url.contains("!${SheetSchemaConstants.COL_LETTER_INFLOW_UUID}4:${SheetSchemaConstants.COL_LETTER_INFLOW_UUID}") -> {
                    val resp = if (sheet2026HasInflow) """{"values":[["credit_two_wb_1"]]}""" else """{"values":[]}"""
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body(resp.toResponseBody(jsonMedia)).build()
                }
                url.contains("!${SheetSchemaConstants.COL_LETTER_DEBIT_UUID}4:${SheetSchemaConstants.COL_LETTER_DEBIT_UUID}") -> {
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body("""{"values":[["txn_jan_1"]]}""".toResponseBody(jsonMedia)).build()
                }
                else -> {
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body("{}".toResponseBody(jsonMedia)).build()
                }
            }
        }

        val client = object : GoogleSheetsClient(OkHttpClient.Builder().addInterceptor(interceptor).build()) {
            override suspend fun readLedgerSnapshot(
                spreadsheetId: String,
                tabFilter: ((String) -> Boolean)?
            ): Result<LedgerWorkbookSnapshot> {
                return if (spreadsheetId == "sheet_2027") {
                    val debitToUse = if (sheet2027Settled) janCarriedDebit.copy(owedToMe = 0.0, status = "Settled") else janCarriedDebit
                    Result.Success(LedgerWorkbookSnapshot("sheet_2027", listOf(MonthTabSnapshot("Jan27", 2, listOf(debitToUse), emptyList(), emptyList())), isComplete = true))
                } else {
                    val inflows = if (sheet2026HasInflow) listOf(inflowRow) else emptyList()
                    Result.Success(LedgerWorkbookSnapshot("sheet_2026", listOf(MonthTabSnapshot("Dec26", 1, listOf(decDebit), emptyList(), inflows)), isComplete = true))
                }
            }

            override suspend fun getSheetTabsWithIds(spreadsheetId: String): Result<Map<String, Int>> {
                return if (spreadsheetId == "sheet_2027") Result.Success(mapOf("Jan27" to 2))
                else Result.Success(mapOf("Dec26" to 1))
            }

            override suspend fun ensureMonthTabReady(spreadsheetId: String, tabName: String): Result<Unit> = Result.Success(Unit)
        }

        val tDao = InMemoryTransactionDao()
        val qDao = InMemoryQueueDao()
        val iDao = InMemoryInflowDao()
        val lDao = InMemoryLineageDao()
        val pDao = InMemoryPayableDao()

        tDao.insert(TransactionEntity(id = "txn_dec_1", timestamp = decTimestamp, dateSerial = decSerial, timeSerial = 0.5, totalAmount = 500.0, myShare = 0.0, owedToMe = 500.0, status = "Pending", merchant = "Dinner", category = "Other", account = "Cash", companions = "Riya"))
        tDao.insert(TransactionEntity(id = "txn_jan_1", timestamp = decTimestamp, dateSerial = decSerial, timeSerial = 0.5, totalAmount = 500.0, myShare = 0.0, owedToMe = 500.0, status = "Pending", merchant = "[Carried from Dec26] Dinner", category = "Other", account = "Cash", companions = "Riya"))

        val executor = AccountingSyncExecutor(
            googleSheetsClient = client,
            googleDriveClient = GoogleDriveClient(OkHttpClient(), object : TokenProvider {
                override fun getAccessToken() = "t"
                override fun refreshAccessToken() = "t"
            }),
            syncQueueDao = qDao,
            lineageDao = lDao,
            transactionDao = tDao,
            inflowDao = iDao,
            payableDao = pDao,
            nextWorkbookIdProvider = { year -> if (year == 2027) "sheet_2027" else null }
        )

        val creditReq = LogCreditRequest(
            requestId = "credit_two_wb_1",
            settler = "Riya",
            amount = 500.0,
            account = "Cash",
            inflowType = "Settlement",
            reason = "Dinner payback",
            timestamp = decTimestamp,
            explicitRefs = emptyList()
        )
        val queueItem = SyncQueueEntity(
            id = 601L,
            transactionId = "credit_two_wb_1",
            operationType = "LOG_CREDIT",
            payloadJson = AccountingRequestJsonAdapter.creditRequestToJson(creditReq)
        )
        qDao.insert(queueItem)

        // Attempt 1: sheet_2026 succeeds, sheet_2027 fails
        val result1 = executor.executeLogCredit(qDao.getById(601L)!!, "sheet_2026", "Dec26")
        assertTrue("Attempt 1 must fail due to sheet_2027 network error: $result1", result1 is Result.Error)
        assertEquals("sheet_2026 written once", 1, sheet2026WriteCalls)
        assertEquals("sheet_2027 attempted once", 1, sheet2027WriteCalls)
        assertTrue("sheet_2026 has inflow row recorded", sheet2026HasInflow)

        // Attempt 2 (retry): network restored on sheet_2027
        failSheet2027 = false
        val result2 = executor.executeLogCredit(qDao.getById(601L)!!, "sheet_2026", "Dec26")
        assertTrue("Attempt 2 retry must succeed: $result2", result2 is Result.Success)

        // Verify: sheet_2026 was NOT written to again! Exactly 1 total write!
        assertEquals("sheet_2026 must not be written duplicate times", 1, sheet2026WriteCalls)
        // sheet_2027 was written on retry! Exactly 2 total calls (1 failed, 1 succeeded)
        assertEquals("sheet_2027 must be written on retry", 2, sheet2027WriteCalls)
        assertTrue("sheet_2027 settled", sheet2027Settled)

        // Room updated to Settled
        assertEquals("Settled", tDao.getById("txn_jan_1")?.status)
    }

    @Test
    fun twoWorkbookCreditFirstCallSucceedsReplyLostThenRetry() = runBlocking {
        val decTimestamp = java.time.Instant.parse("2026-12-25T12:00:00Z").toEpochMilli()
        val decSerial = DateSerialUtils.toDateSerial(decTimestamp)
        val decDebit = rowToDebitRow("Dec26", 4, "txn_dec_1", "Dinner", "Riya", 500.0, 500.0, "Carried Fwd", dateSerial = decSerial)
        val janCarriedDebit = rowToDebitRow("Jan27", 4, "txn_jan_1", "[Carried from Dec26] Dinner", "Riya", 500.0, 500.0, "Pending", dateSerial = decSerial)

        val inflowRow = LedgerInflowRow(
            rowNumber = 4, dateSerial = decSerial, timeSerial = 0.5, account = "Cash",
            inflowType = "Settlement", sender = "Riya", reason = "Dinner payback", amountReceived = 500.0,
            linkedDebits = "Jan27!Row4", uuid = "credit_two_wb_lost"
        )

        var sheet2026HasInflow = false
        var sheet2027Settled = false
        var throwOnReplyLost = true

        var sheet2026WriteCalls = 0
        var sheet2027WriteCalls = 0

        val interceptor = Interceptor { chain ->
            val req = chain.request()
            val url = URLDecoder.decode(req.url.toString(), "UTF-8")
            when {
                url.contains("sheet_2026") && req.method == "POST" && url.contains("values:batchUpdate") -> {
                    sheet2026WriteCalls++
                    sheet2026HasInflow = true
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body("{}".toResponseBody(jsonMedia)).build()
                }
                url.contains("sheet_2027") && req.method == "POST" && url.contains("values:batchUpdate") -> {
                    sheet2027WriteCalls++
                    sheet2027Settled = true
                    if (throwOnReplyLost) {
                        throw IOException("Server written, but reply connection timed out")
                    } else {
                        Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                            .body("{}".toResponseBody(jsonMedia)).build()
                    }
                }
                url.contains("!${SheetSchemaConstants.COL_LETTER_INFLOW_UUID}4:${SheetSchemaConstants.COL_LETTER_INFLOW_UUID}") -> {
                    val resp = if (sheet2026HasInflow) """{"values":[["credit_two_wb_lost"]]}""" else """{"values":[]}"""
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body(resp.toResponseBody(jsonMedia)).build()
                }
                url.contains("!${SheetSchemaConstants.COL_LETTER_DEBIT_UUID}4:${SheetSchemaConstants.COL_LETTER_DEBIT_UUID}") -> {
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body("""{"values":[["txn_jan_1"]]}""".toResponseBody(jsonMedia)).build()
                }
                else -> {
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body("{}".toResponseBody(jsonMedia)).build()
                }
            }
        }

        val client = object : GoogleSheetsClient(OkHttpClient.Builder().addInterceptor(interceptor).build()) {
            override suspend fun readLedgerSnapshot(
                spreadsheetId: String,
                tabFilter: ((String) -> Boolean)?
            ): Result<LedgerWorkbookSnapshot> {
                return if (spreadsheetId == "sheet_2027") {
                    val debitToUse = if (sheet2027Settled) janCarriedDebit.copy(owedToMe = 0.0, status = "Settled") else janCarriedDebit
                    Result.Success(LedgerWorkbookSnapshot("sheet_2027", listOf(MonthTabSnapshot("Jan27", 2, listOf(debitToUse), emptyList(), emptyList())), isComplete = true))
                } else {
                    val inflows = if (sheet2026HasInflow) listOf(inflowRow) else emptyList()
                    Result.Success(LedgerWorkbookSnapshot("sheet_2026", listOf(MonthTabSnapshot("Dec26", 1, listOf(decDebit), emptyList(), inflows)), isComplete = true))
                }
            }

            override suspend fun getSheetTabsWithIds(spreadsheetId: String): Result<Map<String, Int>> {
                return if (spreadsheetId == "sheet_2027") Result.Success(mapOf("Jan27" to 2))
                else Result.Success(mapOf("Dec26" to 1))
            }

            override suspend fun ensureMonthTabReady(spreadsheetId: String, tabName: String): Result<Unit> = Result.Success(Unit)
        }

        val tDao = InMemoryTransactionDao()
        val qDao = InMemoryQueueDao()
        val iDao = InMemoryInflowDao()
        val lDao = InMemoryLineageDao()
        val pDao = InMemoryPayableDao()

        tDao.insert(TransactionEntity(id = "txn_dec_1", timestamp = decTimestamp, dateSerial = decSerial, timeSerial = 0.5, totalAmount = 500.0, myShare = 0.0, owedToMe = 500.0, status = "Pending", merchant = "Dinner", category = "Other", account = "Cash", companions = "Riya"))
        tDao.insert(TransactionEntity(id = "txn_jan_1", timestamp = decTimestamp, dateSerial = decSerial, timeSerial = 0.5, totalAmount = 500.0, myShare = 0.0, owedToMe = 500.0, status = "Pending", merchant = "[Carried from Dec26] Dinner", category = "Other", account = "Cash", companions = "Riya"))

        val executor = AccountingSyncExecutor(
            googleSheetsClient = client,
            googleDriveClient = GoogleDriveClient(OkHttpClient(), object : TokenProvider {
                override fun getAccessToken() = "t"
                override fun refreshAccessToken() = "t"
            }),
            syncQueueDao = qDao,
            lineageDao = lDao,
            transactionDao = tDao,
            inflowDao = iDao,
            payableDao = pDao,
            nextWorkbookIdProvider = { year -> if (year == 2027) "sheet_2027" else null }
        )

        val creditReq = LogCreditRequest(
            requestId = "credit_two_wb_lost",
            settler = "Riya",
            amount = 500.0,
            account = "Cash",
            inflowType = "Settlement",
            reason = "Dinner payback",
            timestamp = decTimestamp,
            explicitRefs = emptyList()
        )
        val queueItem = SyncQueueEntity(
            id = 602L,
            transactionId = "credit_two_wb_lost",
            operationType = "LOG_CREDIT",
            payloadJson = AccountingRequestJsonAdapter.creditRequestToJson(creditReq)
        )
        qDao.insert(queueItem)

        // Attempt 1: sheet_2026 written, sheet_2027 written on server but reply lost
        val result1 = executor.executeLogCredit(qDao.getById(602L)!!, "sheet_2026", "Dec26")
        assertTrue("Attempt 1 must fail due to reply lost: $result1", result1 is Result.Error)
        assertEquals(1, sheet2026WriteCalls)
        assertEquals(1, sheet2027WriteCalls)

        // Attempt 2 (retry): both workbooks detect AlreadyWritten, 0 duplicate writes
        throwOnReplyLost = false
        val result2 = executor.executeLogCredit(qDao.getById(602L)!!, "sheet_2026", "Dec26")
        assertTrue("Attempt 2 retry must succeed: $result2", result2 is Result.Success)

        // Must NOT write duplicate calls to either workbook
        assertEquals("Must not write duplicate to sheet_2026", 1, sheet2026WriteCalls)
        assertEquals("Must not write duplicate to sheet_2027", 1, sheet2027WriteCalls)

        // Room updated to Settled
        assertEquals("Settled", tDao.getById("txn_jan_1")?.status)
    }

    private fun rowToDebit(
        tab: String,
        row: Int,
        uuid: String?,
        desc: String = "Dinner",
        party: String = "Riya",
        amount: Double = 500.0,
        owed: Double = 500.0,
        status: String = "Pending"
    ) = com.financeautomation.domain.model.LedgerDebit(
        tab = tab,
        row = row,
        uuid = uuid,
        dateSerial = 46380,
        timeSerial = 0.5,
        account = "Cash",
        item = desc,
        tripTag = null,
        category = "Other",
        total = amount,
        companions = party,
        myShare = amount - owed,
        owed = owed,
        status = status
    )

    @Test
    fun matchesExplicitRef_blankIdNeverMatchesAnyReference() = runBlocking {
        val client = object : GoogleSheetsClient(OkHttpClient()) {}
        val executor = AccountingSyncExecutor(
            googleSheetsClient = client,
            googleDriveClient = GoogleDriveClient(OkHttpClient(), null),
            syncQueueDao = InMemoryQueueDao(),
            lineageDao = InMemoryLineageDao(),
            transactionDao = InMemoryTransactionDao()
        )

        val debitWithEmptyUuid = rowToDebit("Dec26", 4, "")
        val debitWithBlankUuid = rowToDebit("Dec26", 4, "   ")
        val debitWithNullUuid = rowToDebit("Dec26", 4, null)

        // Blank ID never matches any reference (including empty or blank ref strings)
        org.junit.Assert.assertFalse("Empty debit UUID must not match empty ref", executor.matchesExplicitRef(listOf(""), debitWithEmptyUuid))
        org.junit.Assert.assertFalse("Empty debit UUID must not match blank ref", executor.matchesExplicitRef(listOf("   "), debitWithEmptyUuid))
        org.junit.Assert.assertFalse("Empty debit UUID must not match non-empty ref", executor.matchesExplicitRef(listOf("some_uuid"), debitWithEmptyUuid))
        org.junit.Assert.assertFalse("Blank debit UUID must not match blank ref", executor.matchesExplicitRef(listOf("   "), debitWithBlankUuid))
        org.junit.Assert.assertFalse("Blank debit UUID must not match non-empty ref", executor.matchesExplicitRef(listOf("some_uuid"), debitWithBlankUuid))
        org.junit.Assert.assertFalse("Null debit UUID must not match non-empty ref", executor.matchesExplicitRef(listOf("some_uuid"), debitWithNullUuid))
        org.junit.Assert.assertFalse("Null debit UUID must not match empty ref", executor.matchesExplicitRef(listOf(""), debitWithNullUuid))
    }

    @Test
    fun matchesExplicitRef_row2ReferenceNeverMatchesRow29() = runBlocking {
        val client = object : GoogleSheetsClient(OkHttpClient()) {}
        val executor = AccountingSyncExecutor(
            googleSheetsClient = client,
            googleDriveClient = GoogleDriveClient(OkHttpClient(), null),
            syncQueueDao = InMemoryQueueDao(),
            lineageDao = InMemoryLineageDao(),
            transactionDao = InMemoryTransactionDao()
        )

        val row2Debit = rowToDebit("Dec26", 2, "txn_row_2")
        val row29Debit = rowToDebit("Dec26", 29, "txn_row_29")

        // Exact match on row 2:
        org.junit.Assert.assertTrue("Row 2 must match 'Dec26'!Row2", executor.matchesExplicitRef(listOf("'Dec26'!Row2"), row2Debit))
        org.junit.Assert.assertTrue("Row 2 must match Dec26!Row2", executor.matchesExplicitRef(listOf("Dec26!Row2"), row2Debit))
        org.junit.Assert.assertFalse("Row 2 must NEVER match 'Dec26'!Row29", executor.matchesExplicitRef(listOf("'Dec26'!Row29"), row2Debit))
        org.junit.Assert.assertFalse("Row 2 must NEVER match Dec26!Row29", executor.matchesExplicitRef(listOf("Dec26!Row29"), row2Debit))

        // Exact match on row 29:
        org.junit.Assert.assertTrue("Row 29 must match 'Dec26'!Row29", executor.matchesExplicitRef(listOf("'Dec26'!Row29"), row29Debit))
        org.junit.Assert.assertTrue("Row 29 must match Dec26!Row29", executor.matchesExplicitRef(listOf("Dec26!Row29"), row29Debit))
        org.junit.Assert.assertFalse("Row 29 must NEVER match 'Dec26'!Row2", executor.matchesExplicitRef(listOf("'Dec26'!Row2"), row29Debit))
        org.junit.Assert.assertFalse("Row 29 must NEVER match Dec26!Row2", executor.matchesExplicitRef(listOf("Dec26!Row2"), row29Debit))
    }

    @Test
    fun matchesExplicitRef_referenceWithIdDoesNotMatchRowWithDifferentNonBlankId() = runBlocking {
        val client = object : GoogleSheetsClient(OkHttpClient()) {}
        val executor = AccountingSyncExecutor(
            googleSheetsClient = client,
            googleDriveClient = GoogleDriveClient(OkHttpClient(), null),
            syncQueueDao = InMemoryQueueDao(),
            lineageDao = InMemoryLineageDao(),
            transactionDao = InMemoryTransactionDao()
        )

        val row4Debit = rowToDebit("Dec26", 4, "txn_existing_uuid")

        // 1. Reference carries matching ID: matches
        org.junit.Assert.assertTrue(
            "Reference with matching ID must match",
            executor.matchesExplicitRef(listOf("'Dec26'!Row4 [txn_existing_uuid]"), row4Debit)
        )

        // 2. Reference carries different non-blank ID: must NOT fall through to match by tab and row
        org.junit.Assert.assertFalse(
            "Reference with conflicting ID must NEVER match row with different ID",
            executor.matchesExplicitRef(listOf("'Dec26'!Row4 [txn_other_uuid]"), row4Debit)
        )
        org.junit.Assert.assertFalse(
            "Unquoted reference with conflicting ID must NEVER match row with different ID",
            executor.matchesExplicitRef(listOf("Dec26!Row4(txn_other_uuid)"), row4Debit)
        )

        // 3. Reference without ID: matches by tab and row
        org.junit.Assert.assertTrue(
            "Reference without ID matches by tab and row",
            executor.matchesExplicitRef(listOf("'Dec26'!Row4"), row4Debit)
        )
    }

    @Test
    fun midYearCreditWithoutCarriedDebtMakesNoNextYearLookup() = runBlocking {
        var nextWorkbookLookupCount = 0
        var nextSnapshotReadCount = 0

        val junTimestamp = java.time.Instant.parse("2026-06-15T12:00:00Z").toEpochMilli()
        val junSerial = 46188 // June 15 2026

        val junDebitPending = rowToDebitRow("Jun26", 4, "txn_jun_1", "Lunch", "Riya", 500.0, 500.0, "Pending", dateSerial = junSerial)
        val snapshot2026 = LedgerWorkbookSnapshot(
            spreadsheetId = "sheet_2026",
            monthTabs = listOf(
                MonthTabSnapshot("Jun26", 1, listOf(junDebitPending), emptyList(), emptyList())
            ),
            isComplete = true
        )

        val recorder = SheetRecorder()
        val interceptor = Interceptor { chain ->
            val req = chain.request()
            val url = URLDecoder.decode(req.url.toString(), "UTF-8")
            recorder.requests.add("${req.method} $url")
            val body = when {
                req.method == "POST" && url.contains("values:batchUpdate") -> {
                    val buffer = okio.Buffer()
                    req.body?.writeTo(buffer)
                    recorder.writes.add(buffer.readUtf8())
                    "{}"
                }
                (req.method == "POST" || req.method == "PUT") && (url.contains(":append") || url.contains("/values/")) -> {
                    val buffer = okio.Buffer()
                    req.body?.writeTo(buffer)
                    recorder.appends.add(buffer.readUtf8())
                    "{}"
                }
                url.contains("!${SheetSchemaConstants.COL_LETTER_INFLOW_UUID}4:${SheetSchemaConstants.COL_LETTER_INFLOW_UUID}") -> {
                    """{"values":[]}"""
                }
                url.contains("!${SheetSchemaConstants.COL_LETTER_DEBIT_UUID}4:${SheetSchemaConstants.COL_LETTER_DEBIT_UUID}") -> {
                    """{"values":[["txn_jun_1"]]}"""
                }
                else -> "{}"
            }
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(body.toResponseBody(jsonMedia))
                .build()
        }

        val client = object : GoogleSheetsClient(OkHttpClient.Builder().addInterceptor(interceptor).build()) {
            override suspend fun readLedgerSnapshot(
                spreadsheetId: String,
                tabFilter: ((String) -> Boolean)?
            ): Result<LedgerWorkbookSnapshot> {
                if (spreadsheetId == "sheet_2027") {
                    nextSnapshotReadCount++
                    throw IllegalStateException("Next year sheet should not be read for mid-year credit")
                }
                return Result.Success(snapshot2026)
            }

            override suspend fun getSheetTabsWithIds(spreadsheetId: String): Result<Map<String, Int>> {
                return Result.Success(mapOf("Jun26" to 1))
            }

            override suspend fun ensureMonthTabReady(spreadsheetId: String, tabName: String): Result<Unit> {
                return Result.Success(Unit)
            }
        }

        val qDao = InMemoryQueueDao()
        val tDao = InMemoryTransactionDao()
        tDao.insert(
            TransactionEntity(
                id = "txn_jun_1", timestamp = junTimestamp, dateSerial = junSerial, timeSerial = 0.5,
                totalAmount = 500.0, myShare = 0.0, owedToMe = 500.0, status = "Pending",
                merchant = "Lunch", category = "Other", account = "Cash", companions = "Riya"
            )
        )

        val executor = AccountingSyncExecutor(
            googleSheetsClient = client,
            googleDriveClient = GoogleDriveClient(OkHttpClient(), object : TokenProvider {
                override fun getAccessToken() = "t"
                override fun refreshAccessToken() = "t"
            }),
            syncQueueDao = qDao,
            lineageDao = InMemoryLineageDao(),
            transactionDao = tDao,
            inflowDao = InMemoryInflowDao(),
            payableDao = InMemoryPayableDao(),
            nextWorkbookIdProvider = { year ->
                nextWorkbookLookupCount++
                if (year == 2027) "sheet_2027" else null
            },
            clock = { junTimestamp } // 2026-06-15
        )

        val creditReq = LogCreditRequest(
            requestId = "credit_jun_1",
            settler = "Riya",
            amount = 500.0,
            account = "Cash",
            inflowType = "Settlement",
            reason = "Lunch payback",
            timestamp = junTimestamp,
            explicitRefs = emptyList()
        )
        val queueItem = SyncQueueEntity(
            id = 801L,
            transactionId = "credit_jun_1",
            operationType = "LOG_CREDIT",
            payloadJson = AccountingRequestJsonAdapter.creditRequestToJson(creditReq)
        )
        qDao.insert(queueItem)

        val result = executor.executeLogCredit(queueItem, "sheet_2026", "Jun26")
        assertTrue("executeLogCredit must succeed: $result", result is Result.Success)

        assertEquals("Next year workbook provider must NOT be called for mid-year credit without carried debt", 0, nextWorkbookLookupCount)
        assertEquals("Next year sheet must NOT be read", 0, nextSnapshotReadCount)
    }

    @Test
    fun creditTouchesOnlyOldYearDebtsWhileCarriedCopyExists_writesOnlyToOldYearWorkbook() = runBlocking {
        val decTimestamp = java.time.Instant.parse("2026-12-25T12:00:00Z").toEpochMilli()
        val decSerial = DateSerialUtils.toDateSerial(decTimestamp)

        // Riya has an open Dec26 debt (older, 200) and a carried debt (500) whose copy sits in Jan27
        val decOpenDebit = rowToDebitRow("Dec26", 4, "txn_dec_open", "Lunch", "Riya", 200.0, 200.0, "Pending", dateSerial = decSerial)
        val decCarriedDebit = rowToDebitRow("Dec26", 5, "txn_dec_carried", "Dinner", "Riya", 500.0, 500.0, "Carried Fwd", dateSerial = decSerial)
        val janCarriedDebit = rowToDebitRow("Jan27", 4, "txn_jan_carried", "[Carried from Dec26] Dinner", "Riya", 500.0, 500.0, "Pending", dateSerial = decSerial)

        val snapshot2026 = LedgerWorkbookSnapshot(
            spreadsheetId = "sheet_2026",
            monthTabs = listOf(MonthTabSnapshot("Dec26", 1, listOf(decOpenDebit, decCarriedDebit), emptyList(), emptyList())),
            isComplete = true
        )
        val snapshot2027 = LedgerWorkbookSnapshot(
            spreadsheetId = "sheet_2027",
            monthTabs = listOf(MonthTabSnapshot("Jan27", 2, listOf(janCarriedDebit), emptyList(), emptyList())),
            isComplete = true
        )

        val recordedWrites = mutableListOf<Pair<String, String>>()

        val interceptor = Interceptor { chain ->
            val req = chain.request()
            val url = URLDecoder.decode(req.url.toString(), "UTF-8")
            val buffer = okio.Buffer()
            req.body?.writeTo(buffer)
            val bodyStr = buffer.readUtf8()

            // Strict workbook tab rejection: sheet_2027 has no Dec26, sheet_2026 has no Jan27
            fun targetsTab(tab: String): Boolean {
                val tabPattern = Regex("""['"]?${Regex.escape(tab)}['"]?!""", RegexOption.IGNORE_CASE)
                if (tabPattern.containsMatchIn(url)) return true
                val rangeRegex = Regex(""""range"\s*:\s*"([^"]+)"""")
                for (m in rangeRegex.findAll(bodyStr)) {
                    if (tabPattern.containsMatchIn(m.groupValues[1])) return true
                }
                return false
            }

            if (url.contains("sheet_2027") && targetsTab("Dec26")) {
                throw IllegalStateException("sheet_2027 has no Dec26 tab! Request rejected: $url, body: $bodyStr")
            }
            if (url.contains("sheet_2026") && targetsTab("Jan27")) {
                throw IllegalStateException("sheet_2026 has no Jan27 tab! Request rejected: $url, body: $bodyStr")
            }

            if (req.method == "POST" && (url.contains("values:batchUpdate") || url.contains("values/") || url.contains(":append"))) {
                val wb = if (url.contains("sheet_2027")) "sheet_2027" else "sheet_2026"
                recordedWrites.add(wb to url)
            }

            val respBody = when {
                url.contains("!${SheetSchemaConstants.COL_LETTER_DEBIT_UUID}4:${SheetSchemaConstants.COL_LETTER_DEBIT_UUID}") -> {
                    if (url.contains("sheet_2027")) """{"values":[["txn_jan_carried"]]}"""
                    else """{"values":[["txn_dec_open"],["txn_dec_carried"]]}"""
                }
                url.contains("!${SheetSchemaConstants.COL_LETTER_INFLOW_UUID}4:${SheetSchemaConstants.COL_LETTER_INFLOW_UUID}") -> {
                    """{"values":[]}"""
                }
                else -> "{}"
            }

            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(respBody.toResponseBody(jsonMedia)).build()
        }

        val client = object : GoogleSheetsClient(OkHttpClient.Builder().addInterceptor(interceptor).build()) {
            override suspend fun readLedgerSnapshot(spreadsheetId: String, tabFilter: ((String) -> Boolean)?): Result<LedgerWorkbookSnapshot> =
                when (spreadsheetId) {
                    "sheet_2026" -> Result.Success(snapshot2026)
                    "sheet_2027" -> Result.Success(snapshot2027)
                    else -> Result.Error(IOException("Unknown sheet $spreadsheetId"))
                }
            override suspend fun getSheetTabsWithIds(spreadsheetId: String): Result<Map<String, Int>> =
                when (spreadsheetId) {
                    "sheet_2026" -> Result.Success(mapOf("Dec26" to 1))
                    "sheet_2027" -> Result.Success(mapOf("Jan27" to 2))
                    else -> Result.Error(IOException("Unknown sheet $spreadsheetId"))
                }
            override suspend fun ensureMonthTabReady(spreadsheetId: String, tabName: String): Result<Unit> = Result.Success(Unit)
        }

        val tDao = InMemoryTransactionDao()
        val qDao = InMemoryQueueDao()
        val iDao = InMemoryInflowDao()
        val lDao = InMemoryLineageDao()
        val pDao = InMemoryPayableDao()

        tDao.insert(TransactionEntity(id = "txn_dec_open", timestamp = decTimestamp, dateSerial = decSerial, timeSerial = 0.5, totalAmount = 200.0, myShare = 0.0, owedToMe = 200.0, status = "Pending", merchant = "Lunch", category = "Other", account = "Cash", companions = "Riya"))
        tDao.insert(TransactionEntity(id = "txn_jan_carried", timestamp = decTimestamp, dateSerial = decSerial, timeSerial = 0.5, totalAmount = 500.0, myShare = 0.0, owedToMe = 500.0, status = "Pending", merchant = "[Carried from Dec26] Dinner", category = "Other", account = "Cash", companions = "Riya"))

        val executor = AccountingSyncExecutor(
            googleSheetsClient = client,
            googleDriveClient = GoogleDriveClient(OkHttpClient(), null),
            syncQueueDao = qDao,
            lineageDao = lDao,
            transactionDao = tDao,
            inflowDao = iDao,
            payableDao = pDao,
            nextWorkbookIdProvider = { year -> if (year == 2027) "sheet_2027" else null },
            clock = { decTimestamp }
        )

        // Dec payment of 200 touches ONLY the open Dec26 debt of 200
        val creditReq = LogCreditRequest(
            requestId = "credit_only_old",
            settler = "Riya",
            amount = 200.0,
            account = "Cash",
            inflowType = "Settlement",
            reason = "Lunch payback",
            timestamp = decTimestamp,
            explicitRefs = emptyList()
        )
        val queueItem = SyncQueueEntity(
            id = 901L,
            transactionId = "credit_only_old",
            operationType = "LOG_CREDIT",
            payloadJson = AccountingRequestJsonAdapter.creditRequestToJson(creditReq)
        )
        qDao.insert(queueItem)

        val result = executor.executeLogCredit(qDao.getById(901L)!!, "sheet_2026", "Dec26")
        assertTrue("executeLogCredit must succeed: $result", result is Result.Success)

        // All writes must be to sheet_2026 only; sheet_2027 MUST NOT be written to!
        assertTrue("Writes must occur", recordedWrites.isNotEmpty())
        assertTrue("Every write must target sheet_2026", recordedWrites.all { it.first == "sheet_2026" })
        assertEquals("Zero writes to sheet_2027", 0, recordedWrites.count { it.first == "sheet_2027" })

        // Room state: txn_dec_open settled, txn_jan_carried untouched
        assertEquals("Settled", tDao.getById("txn_dec_open")?.status)
        assertEquals("Pending", tDao.getById("txn_jan_carried")?.status)
    }

    @Test
    fun twoWorkbookCreditBothWritesFailThenRetry() = runBlocking {
        val decTimestamp = java.time.Instant.parse("2026-12-25T12:00:00Z").toEpochMilli()
        val decSerial = DateSerialUtils.toDateSerial(decTimestamp)

        val decDebit = rowToDebitRow("Dec26", 4, "txn_dec_1", "Lunch", "Riya", 200.0, 200.0, "Pending", dateSerial = decSerial)
        val decCarriedDebit = rowToDebitRow("Dec26", 5, "txn_dec_carried_1", "Dinner", "Riya", 300.0, 300.0, "Carried Fwd", dateSerial = decSerial)
        val janCarriedDebit = rowToDebitRow("Jan27", 4, "txn_jan_1", "[Carried from Dec26] Dinner", "Riya", 300.0, 300.0, "Pending", dateSerial = decSerial)

        var sheet2026HasInflow = false
        var sheet2026Settled = false
        var sheet2027Settled = false

        var failWrites = true
        val recordedWrites = mutableListOf<Pair<String, String>>()

        val interceptor = Interceptor { chain ->
            val req = chain.request()
            val url = URLDecoder.decode(req.url.toString(), "UTF-8")
            val buffer = okio.Buffer()
            req.body?.writeTo(buffer)
            val bodyStr = buffer.readUtf8()

            fun targetsTab(tab: String): Boolean {
                val tabPattern = Regex("""['"]?${Regex.escape(tab)}['"]?!""", RegexOption.IGNORE_CASE)
                if (tabPattern.containsMatchIn(url)) return true
                val rangeRegex = Regex(""""range"\s*:\s*"([^"]+)"""")
                for (m in rangeRegex.findAll(bodyStr)) {
                    if (tabPattern.containsMatchIn(m.groupValues[1])) return true
                }
                return false
            }

            if (url.contains("sheet_2027") && targetsTab("Dec26")) {
                throw IllegalStateException("sheet_2027 has no Dec26 tab! Request rejected: $url, body: $bodyStr")
            }
            if (url.contains("sheet_2026") && targetsTab("Jan27")) {
                throw IllegalStateException("sheet_2026 has no Jan27 tab! Request rejected: $url, body: $bodyStr")
            }

            if (req.method == "POST" && (url.contains("values:batchUpdate") || url.contains("values/") || url.contains(":append"))) {
                val wb = if (url.contains("sheet_2027")) "sheet_2027" else "sheet_2026"
                recordedWrites.add(wb to url)
                if (failWrites) {
                    throw IOException("Network error writing to $wb")
                }
                if (wb == "sheet_2026") {
                    sheet2026HasInflow = true
                    sheet2026Settled = true
                } else {
                    sheet2027Settled = true
                }
            }

            val respBody = when {
                url.contains("!${SheetSchemaConstants.COL_LETTER_DEBIT_UUID}4:${SheetSchemaConstants.COL_LETTER_DEBIT_UUID}") -> {
                    if (url.contains("sheet_2027")) """{"values":[["txn_jan_1"]]}"""
                    else """{"values":[["txn_dec_1"],["txn_dec_carried_1"]]}"""
                }
                url.contains("!${SheetSchemaConstants.COL_LETTER_INFLOW_UUID}4:${SheetSchemaConstants.COL_LETTER_INFLOW_UUID}") -> {
                    if (sheet2026HasInflow) """{"values":[["credit_both_fail"]]}""" else """{"values":[]}"""
                }
                else -> "{}"
            }

            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(respBody.toResponseBody(jsonMedia)).build()
        }

        val client = object : GoogleSheetsClient(OkHttpClient.Builder().addInterceptor(interceptor).build()) {
            override suspend fun readLedgerSnapshot(spreadsheetId: String, tabFilter: ((String) -> Boolean)?): Result<LedgerWorkbookSnapshot> =
                when (spreadsheetId) {
                    "sheet_2026" -> {
                        val d = if (sheet2026Settled) decDebit.copy(owedToMe = 0.0, status = "Settled") else decDebit
                        val inflows = if (sheet2026HasInflow) listOf(LedgerInflowRow(4, decSerial, 0.5, "Cash", "Settlement", "Riya", "Combined payback", 500.0, "", "credit_both_fail")) else emptyList()
                        Result.Success(LedgerWorkbookSnapshot("sheet_2026", listOf(MonthTabSnapshot("Dec26", 1, listOf(d, decCarriedDebit), emptyList(), inflows)), isComplete = true))
                    }
                    "sheet_2027" -> {
                        val d = if (sheet2027Settled) janCarriedDebit.copy(owedToMe = 0.0, status = "Settled") else janCarriedDebit
                        Result.Success(LedgerWorkbookSnapshot("sheet_2027", listOf(MonthTabSnapshot("Jan27", 2, listOf(d), emptyList(), emptyList())), isComplete = true))
                    }
                    else -> Result.Error(IOException("Unknown sheet $spreadsheetId"))
                }
            override suspend fun getSheetTabsWithIds(spreadsheetId: String): Result<Map<String, Int>> =
                when (spreadsheetId) {
                    "sheet_2026" -> Result.Success(mapOf("Dec26" to 1))
                    "sheet_2027" -> Result.Success(mapOf("Jan27" to 2))
                    else -> Result.Error(IOException("Unknown sheet $spreadsheetId"))
                }
            override suspend fun ensureMonthTabReady(spreadsheetId: String, tabName: String): Result<Unit> = Result.Success(Unit)
        }

        val tDao = InMemoryTransactionDao()
        val qDao = InMemoryQueueDao()
        val iDao = InMemoryInflowDao()
        val lDao = InMemoryLineageDao()
        val pDao = InMemoryPayableDao()

        tDao.insert(TransactionEntity(id = "txn_dec_1", timestamp = decTimestamp, dateSerial = decSerial, timeSerial = 0.5, totalAmount = 200.0, myShare = 0.0, owedToMe = 200.0, status = "Pending", merchant = "Lunch", category = "Other", account = "Cash", companions = "Riya"))
        tDao.insert(TransactionEntity(id = "txn_dec_carried_1", timestamp = decTimestamp, dateSerial = decSerial, timeSerial = 0.5, totalAmount = 300.0, myShare = 0.0, owedToMe = 300.0, status = "Carried Fwd", merchant = "Dinner", category = "Other", account = "Cash", companions = "Riya"))
        tDao.insert(TransactionEntity(id = "txn_jan_1", timestamp = decTimestamp, dateSerial = decSerial, timeSerial = 0.5, totalAmount = 300.0, myShare = 0.0, owedToMe = 300.0, status = "Pending", merchant = "[Carried from Dec26] Dinner", category = "Other", account = "Cash", companions = "Riya"))

        val executor = AccountingSyncExecutor(
            googleSheetsClient = client,
            googleDriveClient = GoogleDriveClient(OkHttpClient(), null),
            syncQueueDao = qDao,
            lineageDao = lDao,
            transactionDao = tDao,
            inflowDao = iDao,
            payableDao = pDao,
            nextWorkbookIdProvider = { year -> if (year == 2027) "sheet_2027" else null },
            clock = { decTimestamp }
        )

        val creditReq = LogCreditRequest(
            requestId = "credit_both_fail",
            settler = "Riya",
            amount = 500.0,
            account = "Cash",
            inflowType = "Settlement",
            reason = "Combined payback",
            timestamp = decTimestamp,
            explicitRefs = emptyList()
        )
        val queueItem = SyncQueueEntity(
            id = 902L,
            transactionId = "credit_both_fail",
            operationType = "LOG_CREDIT",
            payloadJson = AccountingRequestJsonAdapter.creditRequestToJson(creditReq)
        )
        qDao.insert(queueItem)

        // Attempt 1: fails
        val result1 = executor.executeLogCredit(qDao.getById(902L)!!, "sheet_2026", "Dec26")
        assertTrue("Attempt 1 must fail: $result1", result1 is Result.Error)

        // Attempt 2 (retry): network restored
        failWrites = false
        val preRetryWritesCount = recordedWrites.size
        val result2 = executor.executeLogCredit(qDao.getById(902L)!!, "sheet_2026", "Dec26")
        assertTrue("Attempt 2 retry must succeed: $result2", result2 is Result.Success)

        val retryWrites = recordedWrites.drop(preRetryWritesCount)
        assertTrue("Retry wrote to sheet_2026", retryWrites.any { it.first == "sheet_2026" })
        assertTrue("Retry wrote to sheet_2027", retryWrites.any { it.first == "sheet_2027" })

        assertEquals("Settled", tDao.getById("txn_dec_1")?.status)
        assertEquals("Settled", tDao.getById("txn_jan_1")?.status)
    }

    @Test
    fun twoWorkbookCreditNextYearSucceedsOldYearFailsThenRetry() = runBlocking {
        val decTimestamp = java.time.Instant.parse("2026-12-25T12:00:00Z").toEpochMilli()
        val decSerial = DateSerialUtils.toDateSerial(decTimestamp)

        val decDebit = rowToDebitRow("Dec26", 4, "txn_dec_ny_first", "Lunch", "Riya", 200.0, 200.0, "Pending", dateSerial = decSerial)
        val decCarriedDebit = rowToDebitRow("Dec26", 5, "txn_dec_carried_ny", "Dinner", "Riya", 300.0, 300.0, "Carried Fwd", dateSerial = decSerial)
        val janCarriedDebit = rowToDebitRow("Jan27", 4, "txn_jan_ny_first", "[Carried from Dec26] Dinner", "Riya", 300.0, 300.0, "Pending", dateSerial = decSerial)

        var sheet2026HasInflow = false
        var sheet2026Settled = false
        var sheet2027Settled = true // Next year already succeeded

        var failSheet2026 = true
        val recordedWrites = mutableListOf<Pair<String, String>>()

        val interceptor = Interceptor { chain ->
            val req = chain.request()
            val url = URLDecoder.decode(req.url.toString(), "UTF-8")
            val buffer = okio.Buffer()
            req.body?.writeTo(buffer)
            val bodyStr = buffer.readUtf8()

            fun targetsTab(tab: String): Boolean {
                val tabPattern = Regex("""['"]?${Regex.escape(tab)}['"]?!""", RegexOption.IGNORE_CASE)
                if (tabPattern.containsMatchIn(url)) return true
                val rangeRegex = Regex(""""range"\s*:\s*"([^"]+)"""")
                for (m in rangeRegex.findAll(bodyStr)) {
                    if (tabPattern.containsMatchIn(m.groupValues[1])) return true
                }
                return false
            }

            if (url.contains("sheet_2027") && targetsTab("Dec26")) {
                throw IllegalStateException("sheet_2027 has no Dec26 tab! Request rejected: $url, body: $bodyStr")
            }
            if (url.contains("sheet_2026") && targetsTab("Jan27")) {
                throw IllegalStateException("sheet_2026 has no Jan27 tab! Request rejected: $url, body: $bodyStr")
            }

            if (req.method == "POST" && (url.contains("values:batchUpdate") || url.contains("values/") || url.contains(":append"))) {
                val wb = if (url.contains("sheet_2027")) "sheet_2027" else "sheet_2026"
                recordedWrites.add(wb to url)
                if (wb == "sheet_2026" && failSheet2026) {
                    throw IOException("Network error writing to sheet_2026")
                }
                if (wb == "sheet_2026") {
                    sheet2026HasInflow = true
                    sheet2026Settled = true
                } else {
                    sheet2027Settled = true
                }
            }

            val respBody = when {
                url.contains("!${SheetSchemaConstants.COL_LETTER_DEBIT_UUID}4:${SheetSchemaConstants.COL_LETTER_DEBIT_UUID}") -> {
                    if (url.contains("sheet_2027")) """{"values":[["txn_jan_ny_first"]]}"""
                    else """{"values":[["txn_dec_ny_first"],["txn_dec_carried_ny"]]}"""
                }
                url.contains("!${SheetSchemaConstants.COL_LETTER_INFLOW_UUID}4:${SheetSchemaConstants.COL_LETTER_INFLOW_UUID}") -> {
                    if (sheet2026HasInflow) """{"values":[["credit_ny_first"]]}""" else """{"values":[]}"""
                }
                else -> "{}"
            }

            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(respBody.toResponseBody(jsonMedia)).build()
        }

        val client = object : GoogleSheetsClient(OkHttpClient.Builder().addInterceptor(interceptor).build()) {
            override suspend fun readLedgerSnapshot(spreadsheetId: String, tabFilter: ((String) -> Boolean)?): Result<LedgerWorkbookSnapshot> =
                when (spreadsheetId) {
                    "sheet_2026" -> {
                        val d = if (sheet2026Settled) decDebit.copy(owedToMe = 0.0, status = "Settled") else decDebit
                        val inflows = if (sheet2026HasInflow) listOf(LedgerInflowRow(4, decSerial, 0.5, "Cash", "Settlement", "Riya", "NY First payback", 500.0, "", "credit_ny_first")) else emptyList()
                        Result.Success(LedgerWorkbookSnapshot("sheet_2026", listOf(MonthTabSnapshot("Dec26", 1, listOf(d, decCarriedDebit), emptyList(), inflows)), isComplete = true))
                    }
                    "sheet_2027" -> {
                        val d = if (sheet2027Settled) janCarriedDebit.copy(owedToMe = 0.0, status = "Settled") else janCarriedDebit
                        Result.Success(LedgerWorkbookSnapshot("sheet_2027", listOf(MonthTabSnapshot("Jan27", 2, listOf(d), emptyList(), emptyList())), isComplete = true))
                    }
                    else -> Result.Error(IOException("Unknown sheet $spreadsheetId"))
                }
            override suspend fun getSheetTabsWithIds(spreadsheetId: String): Result<Map<String, Int>> =
                when (spreadsheetId) {
                    "sheet_2026" -> Result.Success(mapOf("Dec26" to 1))
                    "sheet_2027" -> Result.Success(mapOf("Jan27" to 2))
                    else -> Result.Error(IOException("Unknown sheet $spreadsheetId"))
                }
            override suspend fun ensureMonthTabReady(spreadsheetId: String, tabName: String): Result<Unit> = Result.Success(Unit)
        }

        val tDao = InMemoryTransactionDao()
        val qDao = InMemoryQueueDao()
        val iDao = InMemoryInflowDao()
        val lDao = InMemoryLineageDao()
        val pDao = InMemoryPayableDao()

        tDao.insert(TransactionEntity(id = "txn_dec_ny_first", timestamp = decTimestamp, dateSerial = decSerial, timeSerial = 0.5, totalAmount = 200.0, myShare = 0.0, owedToMe = 200.0, status = "Pending", merchant = "Lunch", category = "Other", account = "Cash", companions = "Riya"))
        tDao.insert(TransactionEntity(id = "txn_dec_carried_ny", timestamp = decTimestamp, dateSerial = decSerial, timeSerial = 0.5, totalAmount = 300.0, myShare = 0.0, owedToMe = 300.0, status = "Carried Fwd", merchant = "Dinner", category = "Other", account = "Cash", companions = "Riya"))
        tDao.insert(TransactionEntity(id = "txn_jan_ny_first", timestamp = decTimestamp, dateSerial = decSerial, timeSerial = 0.5, totalAmount = 300.0, myShare = 0.0, owedToMe = 300.0, status = "Pending", merchant = "[Carried from Dec26] Dinner", category = "Other", account = "Cash", companions = "Riya"))

        val executor = AccountingSyncExecutor(
            googleSheetsClient = client,
            googleDriveClient = GoogleDriveClient(OkHttpClient(), null),
            syncQueueDao = qDao,
            lineageDao = lDao,
            transactionDao = tDao,
            inflowDao = iDao,
            payableDao = pDao,
            nextWorkbookIdProvider = { year -> if (year == 2027) "sheet_2027" else null },
            clock = { decTimestamp }
        )

        val creditReq = LogCreditRequest(
            requestId = "credit_ny_first",
            settler = "Riya",
            amount = 500.0,
            account = "Cash",
            inflowType = "Settlement",
            reason = "NY First payback",
            timestamp = decTimestamp,
            explicitRefs = emptyList()
        )
        val plannedPlan = AccountingPlan(
            edits = listOf(
                CellEdit("Dec26", 4, SheetSchemaConstants.COL_LETTER_DEBIT_OWED_TO_ME, 0.0, "txn_dec_ny_first"),
                CellEdit("Dec26", 4, SheetSchemaConstants.COL_LETTER_DEBIT_STATUS, "Settled", "txn_dec_ny_first"),
                CellEdit("Jan27", 4, SheetSchemaConstants.COL_LETTER_DEBIT_OWED_TO_ME, 0.0, "txn_jan_ny_first"),
                CellEdit("Jan27", 4, SheetSchemaConstants.COL_LETTER_DEBIT_STATUS, "Settled", "txn_jan_ny_first")
            ),
            appends = listOf(
                NewRow(
                    table = TableType.INFLOW,
                    tab = "Dec26",
                    cells = listOf(decSerial, 0.5, "Cash", "Settlement", "Riya", "NY First payback", 500.0, "", "credit_ny_first"),
                    uuid = "credit_ny_first"
                )
            ),
            settled = listOf(
                SettledRef("Dec26", 4, "txn_dec_ny_first", 200.0, 0.0),
                SettledRef("Jan27", 4, "txn_jan_ny_first", 300.0, 0.0)
            ),
            sourceWorkbookId = "sheet_2026",
            nextWorkbookId = "sheet_2027",
            nextYear = 2027
        ).let { StoredPlanReplay.withExpectedValues(it, listOf(decDebit.toDomain("Dec26"), janCarriedDebit.toDomain("Jan27")), emptyList()) }

        val queueItem = SyncQueueEntity(
            id = 903L,
            transactionId = "credit_ny_first",
            operationType = "LOG_CREDIT",
            payloadJson = AccountingRequestJsonAdapter.creditRequestToJson(creditReq),
            planJson = AccountingPlanJsonAdapter.toJson(plannedPlan)
        )
        qDao.insert(queueItem)

        // Attempt 1: sheet_2026 fails, while sheet_2027 was already written
        val result1 = executor.executeLogCredit(qDao.getById(903L)!!, "sheet_2026", "Dec26")
        assertTrue("Attempt 1 must fail: $result1", result1 is Result.Error)

        // Attempt 2 (retry): sheet_2026 succeeds, sheet_2027 not duplicated
        failSheet2026 = false
        val preRetryWritesCount = recordedWrites.size
        val result2 = executor.executeLogCredit(qDao.getById(903L)!!, "sheet_2026", "Dec26")
        assertTrue("Attempt 2 retry must succeed: $result2", result2 is Result.Success)

        val retryWrites = recordedWrites.drop(preRetryWritesCount)
        assertTrue("Retry wrote to sheet_2026", retryWrites.any { it.first == "sheet_2026" })
        assertEquals("Retry did not duplicate sheet_2027 write", 0, retryWrites.count { it.first == "sheet_2027" })

        assertEquals("Settled", tDao.getById("txn_dec_ny_first")?.status)
        assertEquals("Settled", tDao.getById("txn_jan_ny_first")?.status)
    }

    @Test
    fun twoWorkbookCreditOldYearReplyLostThenRetry() = runBlocking {
        val decTimestamp = java.time.Instant.parse("2026-12-25T12:00:00Z").toEpochMilli()
        val decSerial = DateSerialUtils.toDateSerial(decTimestamp)

        val decDebit = rowToDebitRow("Dec26", 4, "txn_dec_lost", "Lunch", "Riya", 200.0, 200.0, "Pending", dateSerial = decSerial)
        val decCarriedDebit = rowToDebitRow("Dec26", 5, "txn_dec_carried_lost", "Dinner", "Riya", 300.0, 300.0, "Carried Fwd", dateSerial = decSerial)
        val janCarriedDebit = rowToDebitRow("Jan27", 4, "txn_jan_lost", "[Carried from Dec26] Dinner", "Riya", 300.0, 300.0, "Pending", dateSerial = decSerial)

        var sheet2026HasInflow = false
        var sheet2026Settled = false
        var sheet2027Settled = false

        var throwOnLost2026 = true
        val recordedWrites = mutableListOf<Pair<String, String>>()

        val interceptor = Interceptor { chain ->
            val req = chain.request()
            val url = URLDecoder.decode(req.url.toString(), "UTF-8")
            val buffer = okio.Buffer()
            req.body?.writeTo(buffer)
            val bodyStr = buffer.readUtf8()

            fun targetsTab(tab: String): Boolean {
                val tabPattern = Regex("""['"]?${Regex.escape(tab)}['"]?!""", RegexOption.IGNORE_CASE)
                if (tabPattern.containsMatchIn(url)) return true
                val rangeRegex = Regex(""""range"\s*:\s*"([^"]+)"""")
                for (m in rangeRegex.findAll(bodyStr)) {
                    if (tabPattern.containsMatchIn(m.groupValues[1])) return true
                }
                return false
            }

            if (url.contains("sheet_2027") && targetsTab("Dec26")) {
                throw IllegalStateException("sheet_2027 has no Dec26 tab! Request rejected: $url, body: $bodyStr")
            }
            if (url.contains("sheet_2026") && targetsTab("Jan27")) {
                throw IllegalStateException("sheet_2026 has no Jan27 tab! Request rejected: $url, body: $bodyStr")
            }

            if (req.method == "POST" && (url.contains("values:batchUpdate") || url.contains("values/") || url.contains(":append"))) {
                val wb = if (url.contains("sheet_2027")) "sheet_2027" else "sheet_2026"
                recordedWrites.add(wb to url)
                if (wb == "sheet_2026") {
                    sheet2026HasInflow = true
                    sheet2026Settled = true
                    if (throwOnLost2026) {
                        throw IOException("Server written, but reply timed out for sheet_2026")
                    }
                } else {
                    sheet2027Settled = true
                }
            }

            val respBody = when {
                url.contains("!${SheetSchemaConstants.COL_LETTER_DEBIT_UUID}4:${SheetSchemaConstants.COL_LETTER_DEBIT_UUID}") -> {
                    if (url.contains("sheet_2027")) """{"values":[["txn_jan_lost"]]}"""
                    else """{"values":[["txn_dec_lost"],["txn_dec_carried_lost"]]}"""
                }
                url.contains("!${SheetSchemaConstants.COL_LETTER_INFLOW_UUID}4:${SheetSchemaConstants.COL_LETTER_INFLOW_UUID}") -> {
                    if (sheet2026HasInflow) """{"values":[["credit_lost_2026"]]}""" else """{"values":[]}"""
                }
                else -> "{}"
            }

            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(respBody.toResponseBody(jsonMedia)).build()
        }

        val client = object : GoogleSheetsClient(OkHttpClient.Builder().addInterceptor(interceptor).build()) {
            override suspend fun readLedgerSnapshot(spreadsheetId: String, tabFilter: ((String) -> Boolean)?): Result<LedgerWorkbookSnapshot> =
                when (spreadsheetId) {
                    "sheet_2026" -> {
                        val d = if (sheet2026Settled) decDebit.copy(owedToMe = 0.0, status = "Settled") else decDebit
                        val inflows = if (sheet2026HasInflow) listOf(LedgerInflowRow(4, decSerial, 0.5, "Cash", "Settlement", "Riya", "Lost 2026 payback", 500.0, "", "credit_lost_2026")) else emptyList()
                        Result.Success(LedgerWorkbookSnapshot("sheet_2026", listOf(MonthTabSnapshot("Dec26", 1, listOf(d, decCarriedDebit), emptyList(), inflows)), isComplete = true))
                    }
                    "sheet_2027" -> {
                        val d = if (sheet2027Settled) janCarriedDebit.copy(owedToMe = 0.0, status = "Settled") else janCarriedDebit
                        Result.Success(LedgerWorkbookSnapshot("sheet_2027", listOf(MonthTabSnapshot("Jan27", 2, listOf(d), emptyList(), emptyList())), isComplete = true))
                    }
                    else -> Result.Error(IOException("Unknown sheet $spreadsheetId"))
                }
            override suspend fun getSheetTabsWithIds(spreadsheetId: String): Result<Map<String, Int>> =
                when (spreadsheetId) {
                    "sheet_2026" -> Result.Success(mapOf("Dec26" to 1))
                    "sheet_2027" -> Result.Success(mapOf("Jan27" to 2))
                    else -> Result.Error(IOException("Unknown sheet $spreadsheetId"))
                }
            override suspend fun ensureMonthTabReady(spreadsheetId: String, tabName: String): Result<Unit> = Result.Success(Unit)
        }

        val tDao = InMemoryTransactionDao()
        val qDao = InMemoryQueueDao()
        val iDao = InMemoryInflowDao()
        val lDao = InMemoryLineageDao()
        val pDao = InMemoryPayableDao()

        tDao.insert(TransactionEntity(id = "txn_dec_lost", timestamp = decTimestamp, dateSerial = decSerial, timeSerial = 0.5, totalAmount = 200.0, myShare = 0.0, owedToMe = 200.0, status = "Pending", merchant = "Lunch", category = "Other", account = "Cash", companions = "Riya"))
        tDao.insert(TransactionEntity(id = "txn_dec_carried_lost", timestamp = decTimestamp, dateSerial = decSerial, timeSerial = 0.5, totalAmount = 300.0, myShare = 0.0, owedToMe = 300.0, status = "Carried Fwd", merchant = "Dinner", category = "Other", account = "Cash", companions = "Riya"))
        tDao.insert(TransactionEntity(id = "txn_jan_lost", timestamp = decTimestamp, dateSerial = decSerial, timeSerial = 0.5, totalAmount = 300.0, myShare = 0.0, owedToMe = 300.0, status = "Pending", merchant = "[Carried from Dec26] Dinner", category = "Other", account = "Cash", companions = "Riya"))

        val executor = AccountingSyncExecutor(
            googleSheetsClient = client,
            googleDriveClient = GoogleDriveClient(OkHttpClient(), null),
            syncQueueDao = qDao,
            lineageDao = lDao,
            transactionDao = tDao,
            inflowDao = iDao,
            payableDao = pDao,
            nextWorkbookIdProvider = { year -> if (year == 2027) "sheet_2027" else null },
            clock = { decTimestamp }
        )

        val creditReq = LogCreditRequest(
            requestId = "credit_lost_2026",
            settler = "Riya",
            amount = 500.0,
            account = "Cash",
            inflowType = "Settlement",
            reason = "Lost 2026 payback",
            timestamp = decTimestamp,
            explicitRefs = emptyList()
        )
        val queueItem = SyncQueueEntity(
            id = 904L,
            transactionId = "credit_lost_2026",
            operationType = "LOG_CREDIT",
            payloadJson = AccountingRequestJsonAdapter.creditRequestToJson(creditReq)
        )
        qDao.insert(queueItem)

        // Attempt 1: sheet_2026 reply lost
        val result1 = executor.executeLogCredit(qDao.getById(904L)!!, "sheet_2026", "Dec26")
        assertTrue("Attempt 1 must fail due to reply lost: $result1", result1 is Result.Error)

        // Attempt 2 (retry): sheet_2026 detects AlreadyWritten, sheet_2027 sends
        throwOnLost2026 = false
        val preRetryWritesCount = recordedWrites.size
        val result2 = executor.executeLogCredit(qDao.getById(904L)!!, "sheet_2026", "Dec26")
        assertTrue("Attempt 2 retry must succeed: $result2", result2 is Result.Success)

        val retryWrites = recordedWrites.drop(preRetryWritesCount)
        assertEquals("Retry did not duplicate sheet_2026 write", 0, retryWrites.count { it.first == "sheet_2026" })
        assertTrue("Retry wrote to sheet_2027", retryWrites.any { it.first == "sheet_2027" })

        assertEquals("Settled", tDao.getById("txn_dec_lost")?.status)
        assertEquals("Settled", tDao.getById("txn_jan_lost")?.status)
    }
}
