package com.financeautomation.data.remote

import com.financeautomation.core.constants.SheetSchemaConstants
import com.financeautomation.core.model.Result
import com.financeautomation.core.utils.DateSerialUtils
import com.financeautomation.data.local.entity.SyncQueueEntity
import com.financeautomation.data.local.entity.TransactionEntity
import com.financeautomation.domain.model.LogCreditRequest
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
                req.method == "POST" && url.contains(":append") -> {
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

        // Verify Inflow was written to Jan27
        assertTrue("Inflow must be written to Jan27", recorder.writes.any { it.contains("credit_txn_1") && it.contains("Jan27") })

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
}
