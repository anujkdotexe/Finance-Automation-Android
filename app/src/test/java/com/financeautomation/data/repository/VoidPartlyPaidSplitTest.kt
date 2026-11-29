package com.financeautomation.data.repository

import com.financeautomation.core.constants.SheetSchemaConstants
import com.financeautomation.core.model.Result
import com.financeautomation.core.model.ReviewState
import com.financeautomation.core.model.SyncState
import com.financeautomation.core.model.TransactionStatus
import com.financeautomation.core.utils.DateSerialUtils
import com.financeautomation.domain.model.Transaction
import com.financeautomation.domain.model.VoidBlockedException
import com.financeautomation.domain.model.VoidDecision
import com.financeautomation.domain.repository.PreferencesRepository
import com.financeautomation.money.FakeSheetApplier
import com.financeautomation.testutil.InMemoryInflowDao
import com.financeautomation.testutil.InMemoryLineageDao
import com.financeautomation.testutil.InMemoryPayableDao
import com.financeautomation.testutil.InMemoryQueueDao
import com.financeautomation.testutil.InMemoryTransactionDao
import com.financeautomation.testutil.createTestAccountingSyncExecutor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.lang.reflect.Proxy
import java.time.Instant

/**
 * A split expense that a friend has paid back in part, or that was set off against money owed to that friend, must
 * not be voided: the void would take the share off the books while the payment against it stays. Real repository
 * over [FakeSheetApplier], an injected clock and invented data.
 */
class VoidPartlyPaidSplitTest {

    private val tab = "Nov26"
    private val now = Instant.parse("2026-11-22T10:00:00Z").toEpochMilli()

    private lateinit var sheet: FakeSheetApplier
    private lateinit var tDao: InMemoryTransactionDao
    private lateinit var qDao: InMemoryQueueDao
    private lateinit var pDao: InMemoryPayableDao
    private lateinit var repo: TransactionRepositoryImpl

    @Before
    fun setUp() {
        sheet = FakeSheetApplier(mutableListOf(tab, "Config", "Subscriptions", "Trips"))
        val sheets = sheet.client()
        tDao = InMemoryTransactionDao()
        qDao = InMemoryQueueDao()
        pDao = InMemoryPayableDao()
        val lDao = InMemoryLineageDao()
        val preferences = mutableMapOf<String, String?>(
            PreferencesRepository.KEY_DEFAULT_ACCOUNT to "Cash",
            "spreadsheet_id" to "test_sheet_id",
            PreferencesRepository.KEY_LEDGER_CONFIRMED_WORKBOOK_ID to "test_sheet_id"
        )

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
            inflowDao = InMemoryInflowDao(),
            lineageDao = lDao,
            googleSheetsClient = sheets,
            preferencesRepository = prefs,
            accountingSyncExecutor = createTestAccountingSyncExecutor(
                sheetsClient = sheets, syncQueueDao = qDao, lineageDao = lDao, transactionDao = tDao
            ),
            ioDispatcher = Dispatchers.Unconfined,
            clock = { now }
        )
    }

    private suspend fun sync() {
        val result = repo.syncPendingTransactions(userInitiated = true)
        assertTrue("sync: $result", result is Result.Success)
    }

    private suspend fun logDinner(): String {
        val at = now - 3_600_000L
        val result = repo.insertTransaction(
            Transaction(
                id = "txn_dinner", timestamp = at,
                dateSerial = DateSerialUtils.toDateSerial(at), timeSerial = DateSerialUtils.toTimeSerial(at),
                account = "Cash", merchant = "Dinner", tripTag = "", category = "Food & Drink",
                totalAmount = 900.0, companions = "Asha, Ben", myShare = 300.0, owedToMe = 600.0,
                status = TransactionStatus.PENDING, sourcePackage = "manual",
                reviewState = ReviewState.CONFIRMED, syncState = SyncState.PENDING,
                sheetRowIndex = null, isPossibleDuplicate = false
            )
        )
        assertTrue("insert: $result", result is Result.Success)
        sync()
        return "txn_dinner"
    }

    private suspend fun settle(who: String, amount: Double) {
        val result = repo.logCredit(who, amount, emptyList(), "Cash", "Income", "", now - 60_000L)
        assertTrue("credit: $result", result is Result.Success)
    }

    private fun sheetCell(row: Int, column: String): Any? = sheet.getCell(tab, row, column)

    private fun sheetNumber(row: Int, column: String): Double = sheetCell(row, column).toString().toDouble()

    private suspend fun dinnerRow(): Int = tDao.getById("txn_dinner")!!.sheetRowIndex!!

    private suspend fun assertRefused(result: Result<Unit>) {
        assertTrue("the void must be refused: $result", result is Result.Error)
        val error = (result as Result.Error).exception as VoidBlockedException
        assertEquals(VoidDecision.BlockReason.RECEIVABLE_PARTLY_SETTLED, error.reason)
    }

    private suspend fun assertDinnerStands(owed: Double) {
        val local = tDao.getById("txn_dinner")!!
        assertEquals(900.0, local.totalAmount, 0.001)
        assertEquals(300.0, local.myShare, 0.001)
        assertEquals(owed, local.owedToMe, 0.001)
        assertEquals("Dinner", local.merchant)
        val row = dinnerRow()
        assertEquals("Dinner", sheetCell(row, SheetSchemaConstants.COL_LETTER_DEBIT_DESCRIPTION).toString())
        assertEquals(900.0, sheetNumber(row, SheetSchemaConstants.COL_LETTER_DEBIT_TOTAL_AMOUNT), 0.001)
        assertEquals(owed, sheetNumber(row, "J"), 0.001)
    }

    @Test
    fun aSplitAFriendPaidBackIsNotVoided() = runBlocking {
        val id = logDinner()
        settle("Ben", 300.0)
        sync()
        assertEquals(300.0, tDao.getById(id)!!.owedToMe, 0.001)

        assertRefused(repo.voidTransaction(id, deleteSheetRow = false))
        sync()

        assertDinnerStands(owed = 300.0)
    }

    @Test
    fun aSplitSetOffByAFriendPayingIsNotVoidedEvenWithTheDeleteBox() = runBlocking {
        val id = logDinner()
        val paid = repo.logFriendPaid("Asha", 100.0, "Snack", now - 60_000L)
        assertTrue("friend paid: $paid", paid is Result.Success)
        sync()
        // The whole 100 was set off against the dinner, so nothing is owed to Asha
        assertEquals(500.0, tDao.getById(id)!!.owedToMe, 0.001)
        val debt = pDao.getByUuid((paid as Result.Success).data)!!
        assertEquals("Repaid", debt.repaymentStatus)
        assertEquals(0.0, debt.amountIOwe, 0.001)

        assertRefused(repo.voidTransaction(id, deleteSheetRow = true))
        sync()

        assertDinnerStands(owed = 500.0)
    }

    @Test
    fun aVoidAskedWhileThePaymentIsStillWaitingIsPutBackWithTheSheetValues() = runBlocking {
        val id = logDinner()
        // The payment is recorded on the phone and not sent yet, so the phone cannot know about it
        settle("Ben", 300.0)
        assertTrue(repo.voidTransaction(id, deleteSheetRow = false) is Result.Success)

        sync()

        assertDinnerStands(owed = 300.0)
        assertEquals(VoidDecision.BlockReason.RECEIVABLE_PARTLY_SETTLED, repo.takeVoidBlockedNotice())
    }

    @Test
    fun aSplitNobodyPaidBackIsStillVoided() = runBlocking {
        val id = logDinner()
        val row = dinnerRow()

        assertTrue(repo.voidTransaction(id, deleteSheetRow = false) is Result.Success)
        sync()

        assertEquals("[Void] Dinner", sheetCell(row, SheetSchemaConstants.COL_LETTER_DEBIT_DESCRIPTION).toString())
        assertEquals(0.0, sheetNumber(row, "J"), 0.001)
        assertNull(repo.takeVoidBlockedNotice())
    }
}
