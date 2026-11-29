package com.financeautomation.data.repository

import com.financeautomation.core.constants.SheetSchemaConstants
import com.financeautomation.core.model.SyncState
import com.financeautomation.core.utils.DateSerialUtils
import com.financeautomation.data.local.entity.InflowEntity
import com.financeautomation.data.local.entity.PayableEntity
import com.financeautomation.data.local.entity.SyncQueueEntity
import com.financeautomation.data.local.entity.TransactionEntity
import com.financeautomation.data.remote.AccountingSyncExecutor
import com.financeautomation.data.remote.GoogleDriveClient
import com.financeautomation.data.remote.GoogleSheetsClient
import com.financeautomation.data.remote.TokenProvider
import com.financeautomation.domain.repository.PreferencesRepository
import com.financeautomation.money.FakeSheetApplier
import com.financeautomation.testutil.InMemoryInflowDao
import com.financeautomation.testutil.InMemoryLineageDao
import com.financeautomation.testutil.InMemoryPayableDao
import com.financeautomation.testutil.InMemoryQueueDao
import com.financeautomation.testutil.InMemoryTransactionDao
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Test
import java.lang.reflect.Proxy
import java.time.Instant

/**
 * A new sheet filled from the phone must hold each expense as the phone holds it. Real repository, executor and
 * Sheets client over an in-memory workbook with an injected clock. Invented data.
 */
class RefillKeepsSettledDebtsTest {

    private val now = Instant.parse("2026-12-02T10:00:00Z").toEpochMilli()
    private val november = Instant.parse("2026-11-20T10:00:00Z").toEpochMilli()

    private val sheet = FakeSheetApplier(mutableListOf("Nov26", "Dec26", "Config", "Subscriptions", "Trips"))
    private val oldSheet = FakeSheetApplier(mutableListOf("Nov26", "Dec26", "Config", "Subscriptions", "Trips"))
    private val iDao = InMemoryInflowDao()
    private val pDao = InMemoryPayableDao()
    private val qDao = InMemoryQueueDao()
    private val tDao = InMemoryTransactionDao()
    private val repo: TransactionRepositoryImpl

    init {
        val tokens = object : TokenProvider {
            override fun getAccessToken(): String = "test_token"
            override fun refreshAccessToken(): String = "test_token"
        }
        val http = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
            val request = chain.request()
            if (request.url.toString().contains("workbook_old")) oldSheet.serve(request) else sheet.serve(request)
        }).build()
        val preferences = mutableMapOf<String, String?>()

        @Suppress("UNCHECKED_CAST")
        val prefs: PreferencesRepository = Proxy.newProxyInstance(
            PreferencesRepository::class.java.classLoader,
            arrayOf(PreferencesRepository::class.java)
        ) { _, method, args ->
            when (method.name) {
                "getPreference" -> preferences[args!![0] as String]
                "setPreference" -> { preferences[args!![0] as String] = args[1] as String?; null }
                "getGoogleAccountEmailSync" -> "test@example.com"
                "getSpreadsheetIdForYearSync" -> "workbook_new"
                "getSpreadsheetIdSync" -> "workbook_new"
                "getDefaultAccount" -> flowOf("Cash")
                "getDefaultAccountSync" -> "Cash"
                else -> null
            }
        } as PreferencesRepository

        val sheets = GoogleSheetsClient(http, tokens)
        val lDao = InMemoryLineageDao()
        repo = TransactionRepositoryImpl(
            transactionDao = tDao,
            syncQueueDao = qDao,
            payableDao = pDao,
            inflowDao = iDao,
            lineageDao = lDao,
            googleSheetsClient = sheets,
            preferencesRepository = prefs,
            accountingSyncExecutor = AccountingSyncExecutor(
                googleSheetsClient = sheets,
                googleDriveClient = GoogleDriveClient(http, tokens),
                syncQueueDao = qDao,
                lineageDao = lDao,
                transactionDao = tDao,
                payableDao = pDao,
                inflowDao = iDao,
                previousWorkbookIdProvider = { null },
                nextWorkbookIdProvider = { null },
                clock = { now }
            ),
            ioDispatcher = Dispatchers.Unconfined,
            clock = { now }
        )
    }

    private suspend fun saved(
        id: String, merchant: String, total: Double, share: Double, owed: Double, status: String,
        synced: Boolean = true
    ) = tDao.insert(
        TransactionEntity(
            id = id,
            timestamp = november,
            dateSerial = DateSerialUtils.toDateSerial(november),
            timeSerial = 0.5,
            account = "Cash",
            merchant = merchant,
            category = "Food & Drink",
            totalAmount = total,
            myShare = share,
            owedToMe = owed,
            companions = "Riya",
            status = status,
            syncState = if (synced) SyncState.SYNCED.name else SyncState.PENDING.name,
            reviewState = "CONFIRMED",
            sheetRowIndex = if (synced) 4 else null
        )
    )

    private fun column(letters: String): Int = SheetSchemaConstants.columnIndex(letters) + 1

    private fun rowWith(idColumn: String, id: String): Map<Int, Any?> =
        sheet.grid.values.flatMap { it.values }.single { it[column(idColumn)] == id }

    /** The tab, owed amount and status of the one row with [id]. */
    private fun written(id: String): Triple<String, Double, String> {
        val found = sheet.grid.entries.flatMap { (tab, rows) ->
            rows.entries.filter { it.value[column(SheetSchemaConstants.COL_LETTER_DEBIT_UUID)] == id }
                .map { tab to it.value }
        }
        assertEquals("rows for $id", 1, found.size)
        val (tab, cells) = found.single()
        return Triple(tab, cells[column("J")].toString().toDouble(), cells[column("K")].toString())
    }

    private suspend fun refill() {
        repo.requeueYearForNewWorkbook(2026)
        repeat(3) { repo.syncPendingTransactions(userInitiated = true) }
    }

    @Test
    fun aSettledDebtIsNotOpenedAgain() = runBlocking {
        saved("txn_settled", "Dinner", total = 1200.0, share = 400.0, owed = 0.0, status = "Settled")

        refill()

        assertEquals(Triple("Nov26", 0.0, "Settled"), written("txn_settled"))
    }

    @Test
    fun aCarriedDebtStaysCarriedAndItsCopyGoesToTheNextMonth() = runBlocking {
        saved("txn_origin", "Lunch", total = 900.0, share = 450.0, owed = 400.0, status = "Carried Fwd")
        saved(
            "txn_carried_copy", "[Carried from Nov26] Lunch",
            total = 400.0, share = 0.0, owed = 400.0, status = "Pending"
        )

        refill()

        assertEquals(Triple("Nov26", 400.0, "Carried Fwd"), written("txn_origin"))
        assertEquals(Triple("Dec26", 400.0, "Pending"), written("txn_carried_copy"))
    }

    @Test
    fun voidedRowsThatWereOnTheOldSheetAreCopied() = runBlocking {
        saved("txn_void", "[Void] Metro", total = 0.0, share = 0.0, owed = 0.0, status = "Void")
        iDao.insert(
            InflowEntity(
                id = "inflow_void", timestamp = november, amount = 50.0, account = "Cash",
                inflowType = "Income", source = "Shop", note = "Cashback", status = "VOID"
            )
        )
        pDao.upsert(
            PayableEntity(
                uuid = "pay_void", dateIncurredSerial = DateSerialUtils.toDateSerial(november), timeSerial = 0.5,
                paidBy = "Riya", whatFor = "[Void] Tickets", amountIOwe = 0.0, dateRepaidSerial = null,
                repaymentStatus = "Void", tabName = "Nov26", sheetRowIndex = 4
            )
        )

        refill()

        assertEquals(Triple("Nov26", 0.0, "Void"), written("txn_void"))
        assertEquals(SyncState.VOID.name, tDao.getById("txn_void")!!.syncState)
        val inflow = rowWith(SheetSchemaConstants.COL_LETTER_INFLOW_UUID, "inflow_void")
        assertEquals("[Void] Cashback", inflow[column(SheetSchemaConstants.COL_LETTER_INFLOW_REASON)])
        assertEquals(0.0, inflow[column(SheetSchemaConstants.COL_LETTER_INFLOW_AMOUNT)].toString().toDouble(), 0.001)
        assertEquals("[Void] Tickets", rowWith(SheetSchemaConstants.COL_LETTER_PAYABLE_UUID, "pay_void")[column("Z")])
    }

    @Test
    fun aVoidThatNeverReachedASheetIsNotCopied() = runBlocking {
        saved("txn_never", "[Void] Draft", 0.0, 0.0, 0.0, "Void", synced = false)

        refill()

        val ids = sheet.grid.values.flatMap { rows -> rows.values.mapNotNull { it[column("AD")] } }
        assertEquals(emptyList<Any>(), ids.filter { it == "txn_never" })
    }

    @Test
    fun aCopyGoesBackToTheTabItHadInTheOldSheet() = runBlocking {
        // The carry skipped December: the open copy of a November debt sits in January's tab of the old sheet
        saved("txn_skipped", "[Carried from Oct26] Rent", 400.0, 0.0, 400.0, "Pending")
        oldSheet.setCell("Dec26", 4, column("D"), "[Carried from Oct26] Rent")
        oldSheet.setCell("Dec26", 4, column("A"), DateSerialUtils.toDateSerial(november))
        oldSheet.setCell("Dec26", 4, column("G"), 400.0)
        oldSheet.setCell("Dec26", 4, column("AD"), "txn_skipped")

        repo.requeueYearForNewWorkbook(2026, "workbook_old")
        repeat(3) { repo.syncPendingTransactions(userInitiated = true) }

        assertEquals(Triple("Dec26", 400.0, "Pending"), written("txn_skipped"))
    }

    @Test
    fun anExpenseThatNeverReachedTheOldSheetIsStillCalculated() = runBlocking {
        saved("txn_waiting", "Snacks", total = 300.0, share = 100.0, owed = 200.0, status = "Pending", synced = false)
        qDao.insert(
            SyncQueueEntity(
                transactionId = "txn_waiting",
                operationType = SyncQueueEntity.OP_INSERT,
                payloadJson = "txn_waiting",
                status = SyncQueueEntity.STATUS_PENDING,
                createdAt = november
            )
        )

        repo.requeueYearForNewWorkbook(2026)
        assertEquals(listOf("txn_waiting"), qDao.getAllPending().map { it.payloadJson })
        repeat(2) { repo.syncPendingTransactions(userInitiated = true) }

        // It is December in this test, so the open debt is then carried forward like any other
        assertEquals(Triple("Nov26", 200.0, "Carried Fwd"), written("txn_waiting"))
    }
}
