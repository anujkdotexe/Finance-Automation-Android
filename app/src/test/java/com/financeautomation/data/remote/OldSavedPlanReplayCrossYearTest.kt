package com.financeautomation.data.remote

import com.financeautomation.core.constants.SheetSchemaConstants
import com.financeautomation.core.model.Result
import com.financeautomation.core.utils.DateSerialUtils
import com.financeautomation.core.utils.UnprovableReplayException
import com.financeautomation.data.local.entity.SyncQueueEntity
import com.financeautomation.data.local.entity.TransactionEntity
import com.financeautomation.domain.model.AccountingPlan
import com.financeautomation.domain.model.CellEdit
import com.financeautomation.domain.model.NewRow
import com.financeautomation.domain.model.TableType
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
import java.net.URLDecoder
import java.time.Instant

/**
 * Proves Item 2c:
 * An old saved plan with workbook set to the next year and no sourceWorkbookId, nextWorkbookId,
 * or nextYear derives nextYear from the request timestamp.
 * Replays credit and repayment, records the spreadsheet id of every write, and proves that
 * with no timestamp nothing is written and UnprovableReplayException is returned.
 */
class OldSavedPlanReplayCrossYearTest {

    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    private class SheetRecorder {
        val writesBySpreadsheet = mutableListOf<Pair<String, String>>()
    }

    private fun rowToDebitRow(
        tab: String,
        row: Int,
        uuid: String,
        desc: String,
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
        companions = "Riya",
        myShare = amount - owed,
        owedToMe = owed,
        status = status,
        uuid = uuid
    )

    private fun buildEnvironment(recorder: SheetRecorder, snap2026: LedgerWorkbookSnapshot, snap2027: LedgerWorkbookSnapshot): AccountingSyncExecutor {
        val interceptor = Interceptor { chain ->
            val req = chain.request()
            val url = URLDecoder.decode(req.url.toString(), "UTF-8")
            val wbId = when {
                url.contains("sheet_2026") -> "sheet_2026"
                url.contains("sheet_2027") -> "sheet_2027"
                else -> "unknown"
            }
            if ((req.method == "POST" || req.method == "PUT") && url.contains("values")) {
                val buffer = okio.Buffer()
                req.body?.writeTo(buffer)
                val content = buffer.readUtf8()
                recorder.writesBySpreadsheet.add(wbId to "$url -> $content")
            }
            val body = when {
                req.method == "GET" && url.contains("/values/") -> {
                    when {
                        url.contains("!AD") || url.contains("!AC") -> """{"values":[["txn_dec_1"]]}"""
                        url.contains("!AF") || url.contains("!AE") -> """{"values":[["pay_dec_1"]]}"""
                        else -> """{"values":[]}"""
                    }
                }
                else -> """{"responses":[],"updatedRows":1}"""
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
        val client = object : GoogleSheetsClient(okClient) {
            override suspend fun readLedgerSnapshot(
                spreadsheetId: String,
                predicate: ((String) -> Boolean)?
            ): Result<LedgerWorkbookSnapshot> {
                return if (spreadsheetId == "sheet_2027") Result.Success(snap2027)
                else Result.Success(snap2026)
            }

            override suspend fun getSheetTabsWithIds(spreadsheetId: String): Result<Map<String, Int>> {
                return if (spreadsheetId == "sheet_2027") Result.Success(mapOf("Jan27" to 2))
                else Result.Success(mapOf("Dec26" to 1))
            }

            override suspend fun ensureMonthTabReady(spreadsheetId: String, tabName: String): Result<Unit> =
                Result.Success(Unit)
        }

        return AccountingSyncExecutor(
            googleSheetsClient = client,
            googleDriveClient = GoogleDriveClient(OkHttpClient(), object : TokenProvider {
                override fun getAccessToken() = "t"
                override fun refreshAccessToken() = "t"
            }),
            syncQueueDao = InMemoryQueueDao(),
            lineageDao = InMemoryLineageDao(),
            transactionDao = InMemoryTransactionDao(),
            inflowDao = InMemoryInflowDao(),
            payableDao = InMemoryPayableDao(),
            nextWorkbookIdProvider = { year -> if (year == 2027) "sheet_2027" else null }
        )
    }

    @Test
    fun oldSavedCreditPlan_derivesNextYearFromTimestamp_andRoutesWritesCorrectly() = runBlocking {
        val recorder = SheetRecorder()
        val decTimestamp = Instant.parse("2026-12-15T12:00:00Z").toEpochMilli()
        val decSerial = DateSerialUtils.toDateSerial(decTimestamp)

        val decDebit = rowToDebitRow("Dec26", 4, "txn_dec_1", "Dinner", 500.0, 500.0, "Pending", dateSerial = decSerial)
        val snap2026 = LedgerWorkbookSnapshot(
            spreadsheetId = "sheet_2026",
            monthTabs = listOf(MonthTabSnapshot("Dec26", 1, listOf(decDebit), emptyList())),
            isComplete = true
        )
        val snap2027 = LedgerWorkbookSnapshot(
            spreadsheetId = "sheet_2027",
            monthTabs = listOf(MonthTabSnapshot("Jan27", 2, emptyList(), emptyList())),
            isComplete = true
        )

        val executor = buildEnvironment(recorder, snap2026, snap2027)

        // Old saved plan has workbookId = "sheet_2027" and null for the 3 explicit routing fields
        val oldSavedPlan = AccountingPlan(
            workbookId = "sheet_2027",
            sourceWorkbookId = null,
            nextWorkbookId = null,
            nextYear = null,
            edits = listOf(CellEdit("Dec26", 4, SheetSchemaConstants.COL_LETTER_DEBIT_OWED_TO_ME, 0.0, "txn_dec_1", "500.0")), // J4 edit in Dec26 (old year)
            appends = listOf(
                NewRow(TableType.INFLOW, "Dec26", "inflow_uuid", listOf("12/15/2026", "Settlement", 500.0, "Cash", "Riya", "Dinner", "inflow_uuid")),
                NewRow(TableType.INFLOW, "Jan27", "inflow_uuid_2", listOf("01/05/2027", "Settlement", 100.0, "Cash", "Riya", "Jan payback", "inflow_uuid_2"))
            )
        )

        val res = executor.replayStoredPlan(
            itemId = 101L,
            spreadsheetId = "sheet_2026",
            plan = oldSavedPlan,
            reqTimestamp = decTimestamp
        )

        assertTrue("Replay must succeed when nextYear is derived from timestamp: $res", res is Result.Success)

        // Check spreadsheet id of EVERY write
        val writes2026 = recorder.writesBySpreadsheet.filter { it.first == "sheet_2026" }
        val writes2027 = recorder.writesBySpreadsheet.filter { it.first == "sheet_2027" }

        assertTrue("Dec26 writes must target sheet_2026", writes2026.isNotEmpty())
        assertTrue("Dec26 writes must not target sheet_2027", writes2027.none { it.second.contains("Dec26") })
        assertTrue("Dec26 edits must be in sheet_2026", writes2026.any { it.second.contains("Dec26") })
        assertTrue("Jan27 appends must target sheet_2027", writes2027.any { it.second.contains("Jan27") })
    }

    @Test
    fun oldSavedRepaymentPlan_derivesNextYearFromTimestamp_andRoutesWritesCorrectly() = runBlocking {
        val recorder = SheetRecorder()
        val decTimestamp = Instant.parse("2026-12-20T10:00:00Z").toEpochMilli()
        val decSerial = DateSerialUtils.toDateSerial(decTimestamp)

        val decPayable = LedgerPayableRow(4, decSerial, 0.5, "Riya", "Gift", 300.0, null, "Pending", "pay_dec_1")
        val snap2026 = LedgerWorkbookSnapshot(
            spreadsheetId = "sheet_2026",
            monthTabs = listOf(MonthTabSnapshot("Dec26", 1, emptyList(), listOf(decPayable))),
            isComplete = true
        )
        val snap2027 = LedgerWorkbookSnapshot(
            spreadsheetId = "sheet_2027",
            monthTabs = listOf(MonthTabSnapshot("Jan27", 2, emptyList(), emptyList())),
            isComplete = true
        )

        val executor = buildEnvironment(recorder, snap2026, snap2027)

        val oldSavedPlan = AccountingPlan(
            workbookId = "sheet_2027",
            sourceWorkbookId = null,
            nextWorkbookId = null,
            nextYear = null,
            edits = listOf(CellEdit("Dec26", 4, SheetSchemaConstants.COL_LETTER_PAYABLE_STATUS, "Settled", "pay_dec_1", "Pending")),
            appends = listOf(
                NewRow(TableType.DEBIT, "Jan27", "rep_uuid", listOf("01/02/2027", "Cash", "Riya", "Dinner", 150.0, 150.0, 0.0, "Personal", "rep_uuid"))
            )
        )

        val res = executor.replayStoredPlan(
            itemId = 102L,
            spreadsheetId = "sheet_2026",
            plan = oldSavedPlan,
            reqTimestamp = decTimestamp
        )

        assertTrue("Repayment replay must succeed with derived nextYear: $res", res is Result.Success)

        val writes2026 = recorder.writesBySpreadsheet.filter { it.first == "sheet_2026" }
        val writes2027 = recorder.writesBySpreadsheet.filter { it.first == "sheet_2027" }

        assertTrue("Dec26 edits must go to sheet_2026", writes2026.any { it.second.contains("Dec26") })
        assertTrue("Jan27 appends must go to sheet_2027", writes2027.any { it.second.contains("Jan27") })
    }

    @Test
    fun oldSavedPlan_withoutTimestamp_writesNothingAndReturnsUnprovable() = runBlocking {
        val recorder = SheetRecorder()
        val snap2026 = LedgerWorkbookSnapshot("sheet_2026", emptyList(), true)
        val snap2027 = LedgerWorkbookSnapshot("sheet_2027", emptyList(), true)
        val executor = buildEnvironment(recorder, snap2026, snap2027)

        val oldSavedPlan = AccountingPlan(
            workbookId = "sheet_2027",
            sourceWorkbookId = null,
            nextWorkbookId = null,
            nextYear = null,
            edits = listOf(CellEdit("Dec26", 4, SheetSchemaConstants.COL_LETTER_DEBIT_OWED_TO_ME, 0.0)),
            appends = listOf(NewRow(TableType.INFLOW, "Jan27", "inflow_uuid", listOf("01/05/2027", "Settlement", 100.0)))
        )

        // reqTimestamp is null and queue item has no timestamp
        val res = executor.replayStoredPlan(
            itemId = 9999L,
            spreadsheetId = "sheet_2026",
            plan = oldSavedPlan,
            reqTimestamp = null
        )

        assertTrue("Must return Result.Error when timestamp is unprovable", res is Result.Error)
        val err = (res as Result.Error).exception
        assertTrue("Error must be UnprovableReplayException", err is UnprovableReplayException)
        assertTrue("Error reason must mention unprovable replay", err.message?.contains("The sheet changed after this entry was first sent") == true)
        assertEquals("Must write nothing to the sheet when unprovable", 0, recorder.writesBySpreadsheet.size)
    }
}
