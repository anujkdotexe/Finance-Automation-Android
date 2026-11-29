package com.financeautomation.data.repository

import com.financeautomation.core.model.Result
import com.financeautomation.core.utils.DateSerialUtils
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
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy
import java.time.Instant

/**
 * Income written to the sheet must come back on a new install. Two phones, each with its own empty tables and
 * preferences, share one sheet; the real repository, executor and Sheets client run on both.
 */
class IncomeReadBackTest {

    private val tab = "Nov26"
    private val now = Instant.parse("2026-11-22T10:00:00Z").toEpochMilli()
    private val sheet = FakeSheetApplier(mutableListOf(tab, "Config", "Subscriptions", "Trips"))

    private inner class Phone {
        val inflows = InMemoryInflowDao()
        val queue = InMemoryQueueDao()
        val saved = mutableMapOf<String, String?>(
            PreferencesRepository.KEY_DEFAULT_ACCOUNT to "Cash",
            "spreadsheet_id" to "test_sheet_id",
            PreferencesRepository.KEY_LEDGER_CONFIRMED_WORKBOOK_ID to "test_sheet_id"
        )

        @Suppress("UNCHECKED_CAST")
        private val prefs = Proxy.newProxyInstance(
            PreferencesRepository::class.java.classLoader, arrayOf(PreferencesRepository::class.java)
        ) { _, method, args ->
            when (method.name) {
                "getPreference" -> saved[args!![0] as String]
                "setPreference" -> { saved[args!![0] as String] = args[1] as String?; null }
                "getDefaultAccount" -> flowOf("Cash")
                "getDefaultAccountSync" -> "Cash"
                "getGoogleAccountEmailSync" -> "test@example.com"
                "getSpreadsheetIdSync", "getSpreadsheetIdForYearSync" -> "test_sheet_id"
                else -> null
            }
        } as PreferencesRepository

        private val sheets = sheet.client()
        private val transactions = InMemoryTransactionDao()
        private val lineage = InMemoryLineageDao()
        val repo = TransactionRepositoryImpl(
            transactionDao = transactions,
            syncQueueDao = queue,
            payableDao = InMemoryPayableDao(),
            inflowDao = inflows,
            lineageDao = lineage,
            googleSheetsClient = sheets,
            preferencesRepository = prefs,
            accountingSyncExecutor = createTestAccountingSyncExecutor(
                sheetsClient = sheets, syncQueueDao = queue, lineageDao = lineage, transactionDao = transactions
            ),
            ioDispatcher = Dispatchers.Unconfined,
            clock = { now }
        )

        suspend fun income(who: String, amount: Double, type: String): String {
            val result = repo.logCredit(who, amount, emptyList(), "Cash", type, "T note for $who", now - 3_600_000L)
            assertTrue("credit: $result", result is Result.Success)
            return (result as Result.Success).data
        }

        suspend fun send() {
            val result = repo.syncPendingTransactions(userInitiated = true)
            assertTrue("sync: $result", result is Result.Success)
        }

        suspend fun readAll() {
            val result = repo.reconcileWithSheetOutcome(allTabs = true)
            assertTrue("read: $result", result is Result.Success)
        }
    }

    @Test
    fun incomeAndRefundsComeBackOnANewPhoneOnce() = runBlocking {
        val old = Phone()
        val salary = old.income("T Employer", 5000.0, "Income")
        val refund = old.income("T Store", 50.0, "Refund")
        old.send()

        val new = Phone()
        new.readAll()
        new.readAll()

        assertEquals(setOf(salary, refund), new.inflows.storage.keys)
        val back = new.inflows.storage.getValue(salary)
        val first = old.inflows.storage.getValue(salary)
        assertEquals(5000.0, back.amount, 0.001)
        assertEquals("Income", back.inflowType)
        assertEquals("Refund", new.inflows.storage.getValue(refund).inflowType)
        assertEquals("T Employer", back.source)
        assertEquals("Cash", back.account)
        assertEquals(first.note, back.note)
        assertEquals("CONFIRMED", back.status)
        assertEquals(DateSerialUtils.toDateSerial(first.timestamp), DateSerialUtils.toDateSerial(back.timestamp))
        assertTrue("same time to the second", kotlin.math.abs(first.timestamp - back.timestamp) < 1_000L)
    }

    @Test
    fun aPaybackCopiedToAReplacementWorkbookStillCannotBeVoidedAfterAReinstall() = runBlocking {
        val at = now - 7_200_000L
        listOf<Any?>(
            DateSerialUtils.toDateSerial(at), DateSerialUtils.toTimeSerial(at), "Cash", "T Dinner", "", "Food & Drink",
            200.0, "Asha", 100.0, 100.0, "Pending"
        ).forEachIndexed { index, value -> sheet.setCell(tab, 4, index + 1, value) }
        sheet.setCell(tab, 4, 30, "txn_dinner")
        val old = Phone()
        val id = old.income("Asha", 100.0, "Settlement")
        old.send()
        // The replacement workbook starts with no rows
        sheet.grid.getValue(tab).keys.filter { it >= 4 }.forEach { sheet.grid.getValue(tab).remove(it) }
        old.repo.requeueYearForNewWorkbook(2026)
        old.send()

        val new = Phone()
        new.readAll()

        assertTrue("the payback was copied", id in new.inflows.storage.keys)
        val result = new.repo.voidTransaction(id)
        assertTrue("void must be refused: $result", result is Result.Error)
    }

    @Test
    fun voidedIncomeStaysAway() = runBlocking {
        val old = Phone()
        val id = old.income("T Store", 50.0, "Refund")
        old.send()
        assertTrue(old.repo.voidTransaction(id) is Result.Success)
        old.send()

        val new = Phone()
        new.readAll()

        assertEquals(emptySet<String>(), new.inflows.storage.keys)
    }

    @Test
    fun incomeRemovedHereAndNotSentYetIsNotReadBack() = runBlocking {
        val phone = Phone()
        val id = phone.income("T Store", 50.0, "Refund")
        phone.send()
        assertTrue(phone.repo.voidTransaction(id, deleteSheetRow = true) is Result.Success)

        phone.readAll()

        // It waits as void until the deletion reaches the sheet; the read must not make it live again
        assertEquals("VOID", phone.inflows.storage.getValue(id).status)
    }

    @Test
    fun aPaybackThatSettledADebtStillCannotBeVoidedAfterItComesBack() = runBlocking {
        // A split row that "Asha" owes on, as another phone would have written it
        val at = now - 7_200_000L
        listOf<Any?>(
            DateSerialUtils.toDateSerial(at), DateSerialUtils.toTimeSerial(at), "Cash", "T Dinner", "", "Food & Drink",
            200.0, "Asha", 100.0, 100.0, "Pending"
        ).forEachIndexed { index, value -> sheet.setCell(tab, 4, index + 1, value) }
        sheet.setCell(tab, 4, 30, "txn_dinner")
        val old = Phone()
        val id = old.income("Asha", 100.0, "Settlement")
        old.send()

        val new = Phone()
        new.readAll()

        val result = new.repo.voidTransaction(id)
        assertTrue("void must be refused: $result", result is Result.Error)
        assertEquals("CONFIRMED", new.inflows.storage.getValue(id).status)
    }
}
