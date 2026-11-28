package com.financeautomation.data.remote

import com.financeautomation.core.constants.SheetSchemaConstants
import com.financeautomation.core.model.Result
import com.financeautomation.core.utils.DateSerialUtils
import com.financeautomation.data.local.entity.SyncQueueEntity
import com.financeautomation.data.local.entity.TransactionEntity
import com.financeautomation.domain.model.AccountingPlan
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
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.URLDecoder
import java.time.Instant

/**
 * Proves Task A3:
 * (a) A saved plan with no edits looks across all month tabs so a row moved to another month is not added twice.
 * (b) The lookup before an append in applyAccountingPlan falls back to older id column when tab exceeds grid limits,
 *     and strictly retries on incomplete/failed reads.
 */
class SavedPlanRetryGapsTest {

    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    private class SheetRecorder {
        val requests = mutableListOf<String>()
        val writes = mutableListOf<String>()
    }

    private fun rowToDebitRow(
        tab: String,
        row: Int,
        uuid: String,
        desc: String,
        amount: Double,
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
        companions = "Personal",
        myShare = amount,
        owedToMe = 0.0,
        status = "Personal",
        uuid = uuid
    )

    @Test
    fun savedPlanWithNoEditsDoesNotDuplicateRowMovedToAnotherMonth() = runBlocking {
        val recorder = SheetRecorder()

        val now = Instant.parse("2026-12-15T12:00:00Z").toEpochMilli()
        val decSerial = DateSerialUtils.toDateSerial(now)

        // The row was planned for Nov26, but is already on the sheet in Dec26 (e.g. moved by carry or user)
        val decDebit = rowToDebitRow("Dec26", 4, "txn_saved_1", "Groceries", 150.0, dateSerial = decSerial)

        val snapshot = LedgerWorkbookSnapshot(
            spreadsheetId = "sheet_1",
            monthTabs = listOf(
                MonthTabSnapshot("Nov26", 1, emptyList(), emptyList()),
                MonthTabSnapshot("Dec26", 2, listOf(decDebit), emptyList())
            ),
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
                    recorder.writes.add("$url -> $content")
                    """{"responses":[],"updatedRows":1}"""
                }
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
            ): Result<LedgerWorkbookSnapshot> = Result.Success(snapshot)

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
            clock = { now }
        )

        // Saved plan with NO edits and 1 append targeting Nov26
        val plan = AccountingPlan(
            edits = emptyList(),
            appends = listOf(
                NewRow(
                    table = TableType.DEBIT,
                    tab = "Nov26",
                    cells = listOf(decSerial, 0.5, "Cash", "Groceries", "", "Other", 150.0, "Personal", 150.0, 0.0, "Personal", ""),
                    uuid = "txn_saved_1"
                )
            ),
            settled = emptyList()
        )

        val res = executor.replayStoredPlan(101L, "sheet_1", plan)
        assertTrue("Replay must succeed: $res", res is Result.Success)

        // Because the row is already in Dec26 of the snapshot, it must NOT append it again to Nov26
        assertTrue("Must not write duplicate append to Nov26", recorder.writes.none { it.contains("Nov26") })
    }

    @Test
    fun lookupBeforeAppendFallsBackWhenTabExceedsGridLimits() = runBlocking {
        val recorder = SheetRecorder()

        val interceptor = Interceptor { chain ->
            val req = chain.request()
            val url = URLDecoder.decode(req.url.toString(), "UTF-8")
            recorder.requests.add("${req.method} $url")
            val body = when {
                // Primary UUID lookup on column AD returns 400 exceeds grid limits on older 31-column tab
                url.contains("!${SheetSchemaConstants.COL_LETTER_DEBIT_UUID}4:") -> {
                    return@Interceptor Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(400)
                        .message("Bad Request")
                        .body("""{"error":{"message":"Range ('Nov26'!AD4:AD) exceeds grid limits. Max columns: 31"}}""".toResponseBody(jsonMedia))
                        .build()
                }
                // Fallback V1 lookup on column AC: row is not yet on sheet
                url.contains("!${SheetSchemaConstants.COL_LETTER_DEBIT_UUID_V1}4:") -> {
                    """{"values":[]}"""
                }
                (req.method == "POST" || req.method == "PUT") && url.contains("values") -> {
                    val buffer = okio.Buffer()
                    req.body?.writeTo(buffer)
                    val content = buffer.readUtf8()
                    recorder.writes.add("$url -> $content")
                    """{"responses":[],"updatedRows":1}"""
                }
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
        val emptySnapshot = LedgerWorkbookSnapshot(
            spreadsheetId = "sheet_1",
            monthTabs = listOf(MonthTabSnapshot("Nov26", 1, emptyList(), emptyList())),
            isComplete = true
        )
        val sheets = object : GoogleSheetsClient(okClient) {
            override suspend fun readLedgerSnapshot(
                spreadsheetId: String,
                predicate: ((String) -> Boolean)?
            ): Result<LedgerWorkbookSnapshot> = Result.Success(emptySnapshot)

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
            lineageDao = lDao
        )

        // Try to apply an append for a new row on an older 31-column tab
        val plan = AccountingPlan(
            edits = emptyList(),
            appends = listOf(
                NewRow(
                    table = TableType.DEBIT,
                    tab = "Nov26",
                    cells = listOf(46380, 0.5, "Cash", "Dinner", "", "Other", 100.0, "Personal", 100.0, 0.0, "Personal", ""),
                    uuid = "txn_new_v1"
                )
            )
        )

        val res = executor.replayStoredPlan(102L, "sheet_1", plan)
        assertTrue("Replay must succeed through V1 fallback and write append: $res", res is Result.Success)

        // Must append to Nov26 after falling back through grid limits
        assertTrue("Must append row to Nov26", recorder.writes.any { it.contains("Nov26") })
    }

    @Test
    fun lookupBeforeAppendRetriesOnIncompleteRead() = runBlocking {
        val interceptor = Interceptor { chain ->
            val req = chain.request()
            // 500 server error during lookup
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(500)
                .message("Internal Server Error")
                .body("""{"error":{"code":500,"message":"Backend Error"}}""".toResponseBody(jsonMedia))
                .build()
        }

        val okClient = OkHttpClient.Builder().addInterceptor(interceptor).build()
        val emptySnapshot = LedgerWorkbookSnapshot(
            spreadsheetId = "sheet_1",
            monthTabs = listOf(MonthTabSnapshot("Nov26", 1, emptyList(), emptyList())),
            isComplete = true
        )
        val sheets = object : GoogleSheetsClient(okClient) {
            override suspend fun readLedgerSnapshot(
                spreadsheetId: String,
                predicate: ((String) -> Boolean)?
            ): Result<LedgerWorkbookSnapshot> = Result.Success(emptySnapshot)

            override suspend fun ensureMonthTabReady(spreadsheetId: String, tabName: String): Result<Unit> =
                Result.Success(Unit)
        }

        val executor = AccountingSyncExecutor(
            googleSheetsClient = sheets,
            googleDriveClient = GoogleDriveClient(okClient, null),
            syncQueueDao = InMemoryQueueDao(),
            payableDao = InMemoryPayableDao(),
            transactionDao = InMemoryTransactionDao(),
            lineageDao = InMemoryLineageDao()
        )

        val plan = AccountingPlan(
            edits = emptyList(),
            appends = listOf(
                NewRow(
                    table = TableType.DEBIT,
                    tab = "Nov26",
                    cells = listOf(46380, 0.5, "Cash", "Dinner", "", "Other", 100.0, "Personal", 100.0, 0.0, "Personal", ""),
                    uuid = "txn_retry_1"
                )
            )
        )

        val res = executor.replayStoredPlan(103L, "sheet_1", plan)
        // Must fail with Result.Error so the queue item is retried
        assertTrue("Must return Result.Error on 500 lookup error: $res", res is Result.Error)
    }
}
