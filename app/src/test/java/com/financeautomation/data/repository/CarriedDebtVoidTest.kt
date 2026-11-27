package com.financeautomation.data.repository

import com.financeautomation.core.constants.SheetSchemaConstants
import com.financeautomation.core.model.Result
import com.financeautomation.core.model.ReviewState
import com.financeautomation.core.model.SyncState
import com.financeautomation.core.model.TransactionStatus
import com.financeautomation.core.utils.DateSerialUtils
import com.financeautomation.data.local.entity.SyncQueueEntity
import com.financeautomation.data.remote.AccountingSyncExecutor
import com.financeautomation.data.remote.GoogleDriveClient
import com.financeautomation.domain.model.Transaction
import com.financeautomation.domain.model.VoidBlockedException
import com.financeautomation.domain.model.VoidDecision
import com.financeautomation.domain.repository.PreferencesRepository
import com.financeautomation.domain.utils.AccountingUtils
import com.financeautomation.money.FakeSheetApplier
import com.financeautomation.testutil.InMemoryInflowDao
import com.financeautomation.testutil.InMemoryLineageDao
import com.financeautomation.testutil.InMemoryPayableDao
import com.financeautomation.testutil.InMemoryQueueDao
import com.financeautomation.testutil.InMemoryTransactionDao
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy
import java.time.Instant

/**
 * Voiding an entry whose debt was carried into a later month. The debt is logged, delivered and carried through the
 * production repository, executor and Sheets client over an in-memory workbook, with an injected clock.
 */
class CarriedDebtVoidTest {

    private val now = Instant.parse("2026-11-22T10:00:00Z").toEpochMilli()
    private val october = Instant.parse("2026-10-20T10:00:00Z").toEpochMilli()
    private val sheet = FakeSheetApplier(mutableListOf("Oct26", "Nov26", "Dec26", "Config", "Subscriptions", "Trips"))
    private val tDao = InMemoryTransactionDao()
    private val qDao = InMemoryQueueDao()
    private val pDao = InMemoryPayableDao()
    private val repo: TransactionRepositoryImpl

    init {
        val preferences = mutableMapOf<String, String?>()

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
                "getSpreadsheetIdSync", "getSpreadsheetIdForYearSync" -> "test_sheet_id"
                else -> null
            }
        } as PreferencesRepository

        val sheets = sheet.client()
        val lDao = InMemoryLineageDao()
        repo = TransactionRepositoryImpl(
            transactionDao = tDao,
            syncQueueDao = qDao,
            payableDao = pDao,
            inflowDao = InMemoryInflowDao(),
            lineageDao = lDao,
            googleSheetsClient = sheets,
            preferencesRepository = prefs,
            accountingSyncExecutor = AccountingSyncExecutor(
                googleSheetsClient = sheets,
                googleDriveClient = GoogleDriveClient(OkHttpClient(), null),
                syncQueueDao = qDao,
                lineageDao = lDao,
                transactionDao = tDao,
                payableDao = pDao,
                clock = { now }
            ),
            ioDispatcher = Dispatchers.Unconfined,
            clock = { now }
        )
    }

    private suspend fun syncAll() {
        // The first run delivers and queues the catch up carry, the second one runs it
        repeat(2) { repo.syncPendingTransactions(userInitiated = true) }
    }

    private fun cell(tab: String, row: Int, column: String): Any? = sheet.getCell(tab, row, column)

    private fun rowWith(tab: String, column: String, value: String): Int =
        (4..40).first { cell(tab, it, column) == value }

    private fun copyRow(tab: String, column: String): Int =
        (4..40).first { cell(tab, it, column)?.toString()?.startsWith("[Carried from Oct26]") == true }

    private fun snapshotOfSheet(): Map<String, String> = listOf("Oct26", "Nov26").associateWith { tab ->
        (4..12).joinToString("\n") { row -> sheet.getRow(tab, row).toString() }
    }

    private data class Carried(val expenseId: String, val originalRow: Int, val copyRow: Int)

    private suspend fun carriedFriendPaid(): Carried {
        val payId = (repo.logFriendPaid("Riya", 500.0, "Dinner", october) as Result.Success).data
        syncAll()
        return Carried(
            AccountingUtils.linkedExpenseIdForPayable(payId)!!,
            rowWith("Oct26", SheetSchemaConstants.COL_LETTER_PAYABLE_UUID, payId),
            copyRow("Nov26", "Z")
        )
    }

    private suspend fun carriedSplit(): Carried {
        val expense = Transaction(
            id = "txn_split_oct", timestamp = october, dateSerial = DateSerialUtils.toDateSerial(october),
            timeSerial = DateSerialUtils.toTimeSerial(october), account = "Cash", merchant = "Villa",
            category = "Travel", totalAmount = 1000.0, companions = "Asha", myShare = 400.0, owedToMe = 600.0,
            status = TransactionStatus.PENDING, reviewState = ReviewState.CONFIRMED, syncState = SyncState.PENDING
        )
        assertTrue(repo.insertTransaction(expense) is Result.Success)
        syncAll()
        return Carried(
            expense.id,
            rowWith("Oct26", SheetSchemaConstants.COL_LETTER_DEBIT_UUID, expense.id),
            copyRow("Nov26", "D")
        )
    }

    private suspend fun iOwe(): Double = pDao.getPending().sumOf { it.amountIOwe }

    private suspend fun othersOwe(): Double = tDao.getTransactionsFlow().first()
        .filter { it.status == TransactionStatus.PENDING.value }.sumOf { it.owedToMe }

    private suspend fun valueWritesWhile(block: suspend () -> Unit): List<String> {
        val before = sheet.calls.size
        block()
        return sheet.calls.drop(before)
            .filter { it.method == "POST" && (it.url.contains("values:batchUpdate") || it.url.contains("values:batchClear")) }
            .map { it.body }
    }

    @Test
    fun anUntouchedCarriedDebtIsVoidedWithItsExpenseInOneWrite() = runBlocking {
        val c = carriedFriendPaid()
        assertEquals(500.0, iOwe(), 0.001)

        assertTrue(repo.voidTransaction(c.expenseId, deleteSheetRow = false) is Result.Success)
        val writes = valueWritesWhile { repo.syncPendingTransactions(userInitiated = true) }

        assertEquals("one write carries every change", 1, writes.size)
        val expenseRow = rowWith("Oct26", SheetSchemaConstants.COL_LETTER_DEBIT_UUID, c.expenseId)
        assertEquals("Void", cell("Oct26", expenseRow, "K"))
        assertEquals("Void", cell("Oct26", c.originalRow, "AC"))
        assertEquals("Void", cell("Nov26", c.copyRow, "AC"))
        assertEquals(0.0, cell("Nov26", c.copyRow, "AA").toString().toDouble(), 0.001)
        assertEquals(0.0, iOwe(), 0.001)
        assertNull(repo.takeVoidBlockedNotice())
    }

    @Test
    fun theDeleteBoxClearsEveryRowOfAnUntouchedCarriedDebt() = runBlocking {
        val c = carriedFriendPaid()

        repo.voidTransaction(c.expenseId, deleteSheetRow = true)
        repo.syncPendingTransactions(userInitiated = true)

        listOf("Oct26" to c.originalRow, "Nov26" to c.copyRow).forEach { (tab, row) ->
            assertNull(cell(tab, row, "Z"))
            assertNull(cell(tab, row, SheetSchemaConstants.COL_LETTER_PAYABLE_UUID))
        }
        assertNull(tDao.getById(c.expenseId))
        assertEquals(0.0, iOwe(), 0.001)
    }

    private suspend fun assertRefused(expenseId: String, reason: VoidDecision.BlockReason, sheetBefore: Map<String, String>) {
        assertEquals("the sheet is not changed", sheetBefore, snapshotOfSheet())
        assertEquals(reason, repo.takeVoidBlockedNotice())
        assertTrue(tDao.getById(expenseId)!!.status != TransactionStatus.VOID.value)
        assertTrue(qDao.getAllQueueFlow().first().none { it.operationType == SyncQueueEntity.OP_VOID })
    }

    @Test
    fun aCarriedCopyRepaidInPartOnTheSheetRefusesTheWholeVoid() = runBlocking {
        val c = carriedFriendPaid()
        sheet.setCell("Nov26", c.copyRow, SheetSchemaConstants.columnIndex("AA") + 1, 200.0)
        sheet.setCell("Nov26", c.copyRow, SheetSchemaConstants.columnIndex("AC") + 1, "Partial")
        val before = snapshotOfSheet()

        repo.voidTransaction(c.expenseId, deleteSheetRow = false)
        repo.syncPendingTransactions(userInitiated = true)

        assertRefused(c.expenseId, VoidDecision.BlockReason.DEBT_PARTIALLY_OR_FULLY_REPAID, before)
    }

    @Test
    fun aCarriedDebtWhoseCopyCannotBeFoundIsRefused() = runBlocking {
        val c = carriedFriendPaid()
        // As when the debt went on into another year's workbook: no copy follows the carried row here
        sheet.setCell("Nov26", c.copyRow, SheetSchemaConstants.columnIndex("Z") + 1, "Something unrelated")
        val before = snapshotOfSheet()

        repo.voidTransaction(c.expenseId, deleteSheetRow = true)
        repo.syncPendingTransactions(userInitiated = true)

        assertRefused(c.expenseId, VoidDecision.BlockReason.DEBT_CARRIED_FORWARD, before)
    }

    @Test
    fun aRepaymentThisDeviceRecordedOnTheCopyBlocksAtOnce() = runBlocking {
        val c = carriedFriendPaid()
        assertTrue(repo.logRepayment("Riya", 100.0, null, now) is Result.Success)

        val result = repo.voidTransaction(c.expenseId, deleteSheetRow = false)

        assertEquals(
            VoidDecision.BlockReason.DEBT_PARTIALLY_OR_FULLY_REPAID,
            ((result as Result.Error).exception as VoidBlockedException).reason
        )
    }

    @Test
    fun aFailedReadOfTheLaterTabsChangesNothingAndIsRetried() = runBlocking {
        val c = carriedFriendPaid()
        repo.voidTransaction(c.expenseId, deleteSheetRow = false)
        val before = snapshotOfSheet()
        sheet.forceFindRowError = true

        assertTrue(repo.syncPendingTransactions(userInitiated = true) is Result.Error)

        assertEquals(before, snapshotOfSheet())
        assertTrue(qDao.getAllPending().any { it.operationType == SyncQueueEntity.OP_VOID })
    }

    @Test
    fun anUntouchedCarriedReceivableIsVoidedOnBothRows() = runBlocking {
        val c = carriedSplit()

        repo.voidTransaction(c.expenseId, deleteSheetRow = false)
        repo.syncPendingTransactions(userInitiated = true)

        assertEquals("Void", cell("Oct26", c.originalRow, "K"))
        assertEquals("Void", cell("Nov26", c.copyRow, "K"))
        assertEquals(0.0, cell("Nov26", c.copyRow, "J").toString().toDouble(), 0.001)
        assertEquals(0.0, othersOwe(), 0.001)
    }

    @Test
    fun aCarriedReceivablePartlySettledOnTheCopyRefusesTheWholeVoid() = runBlocking {
        val c = carriedSplit()
        sheet.setCell("Nov26", c.copyRow, SheetSchemaConstants.columnIndex("J") + 1, 250.0)
        val before = snapshotOfSheet()

        repo.voidTransaction(c.expenseId, deleteSheetRow = false)
        repo.syncPendingTransactions(userInitiated = true)

        assertRefused(c.expenseId, VoidDecision.BlockReason.DEBT_PARTIALLY_OR_FULLY_REPAID, before)
    }

    @Test
    fun userVoidOfCarriedCopyIsRefusedBeforeModifyingRoomQueueOrSheet() = runBlocking {
        val c = carriedSplit()
        val copy = tDao.rows.values.first { it.merchant.startsWith("[Carried from Oct26]") }
        val beforeSheet = snapshotOfSheet()
        val beforeRoom = tDao.getById(copy.id)
        val beforeQueue = qDao.getAllPending()

        // 1. User calls voidTransaction on the copy
        val result = repo.voidTransaction(copy.id, deleteSheetRow = false)
        assertTrue("Void must be refused with Result.Error", result is Result.Error)
        val err = (result as Result.Error).exception
        assertTrue("Exception must be VoidBlockedException", err is VoidBlockedException)
        val blocked = err as VoidBlockedException
        assertEquals(VoidDecision.BlockReason.CARRIED_COPY, blocked.reason)
        assertEquals("Oct26", blocked.sourceMonth)
        assertTrue(blocked.message.contains("Oct26"))

        // Assert: nothing changed in Room, Queue, or Sheet
        assertEquals(beforeRoom, tDao.getById(copy.id))
        assertEquals(beforeQueue, qDao.getAllPending())
        assertEquals(beforeSheet, snapshotOfSheet())
    }

    @Test
    fun everyEntryPointRefusesCarriedCopyVoid() = runBlocking {
        val c = carriedSplit()
        val copy = tDao.rows.values.first { it.merchant.startsWith("[Carried from Oct26]") }

        // Entry point 1: voidTransaction(id)
        val res1 = repo.voidTransaction(copy.id)
        assertTrue(res1 is Result.Error && (res1.exception as VoidBlockedException).reason == VoidDecision.BlockReason.CARRIED_COPY)

        // Entry point 2: voidTransaction(id, deleteSheetRow = true)
        val res2 = repo.voidTransaction(copy.id, deleteSheetRow = true)
        assertTrue(res2 is Result.Error && (res2.exception as VoidBlockedException).reason == VoidDecision.BlockReason.CARRIED_COPY)

        // Entry point 3: discardLocalOnly(id, voidIt = true)
        val res3 = repo.discardLocalOnly(copy.id, voidIt = true)
        assertTrue(res3 is Result.Error && (res3.exception as VoidBlockedException).reason == VoidDecision.BlockReason.CARRIED_COPY)
    }

    @Test
    fun queuedCopyVoidIsRefusedAtDeliveryAndPhoneRestored() = runBlocking {
        val c = carriedSplit()
        val copy = tDao.rows.values.first { it.merchant.startsWith("[Carried from Oct26]") }

        // Simulate an older build that queued a void for the copy directly
        val voidReq = com.financeautomation.domain.model.VoidExpenseRequest(
            id = copy.id,
            deleteSheetRow = false,
            prior = com.financeautomation.domain.model.VoidPriorState(
                totalAmount = copy.totalAmount,
                myShare = copy.myShare,
                owedToMe = copy.owedToMe,
                status = copy.status,
                merchant = copy.merchant,
                syncState = copy.syncState,
                reviewState = copy.reviewState
            )
        )
        // Mark local txn as VOID as an older build would have done
        tDao.voidTransaction(copy.id, "[Void] ${copy.merchant}")
        val queueId = qDao.insert(
            SyncQueueEntity(
                transactionId = copy.id,
                operationType = SyncQueueEntity.OP_VOID,
                payloadJson = com.financeautomation.data.remote.AccountingRequestJsonAdapter.voidExpenseRequestToJson(voidReq),
                status = SyncQueueEntity.STATUS_PENDING
            )
        )

        // Sync runs delivery
        repo.syncPendingTransactions(userInitiated = true)

        // 1. Phone must be restored (not VOID)
        val restored = tDao.getById(copy.id)
        assertEquals(TransactionStatus.PENDING.value, restored?.status)
        assertEquals(copy.merchant, restored?.merchant)

        // 2. Queue item must be marked FAILED with reason naming source month
        val queueItem = qDao.getById(queueId)
        assertEquals(SyncQueueEntity.STATUS_FAILED, queueItem?.status)
        assertEquals(com.financeautomation.core.utils.SyncErrorKind.CARRIED_COPY.name, queueItem?.lastErrorKind)
        assertTrue(
            "Detail must name source month Oct26",
            queueItem?.lastErrorDetail?.contains("Oct26") == true
        )
    }

    @Test
    fun ordinaryVoidUnchangedAndVoidOriginalVoidsCopies() = runBlocking {
        val c = carriedSplit()
        val copy = tDao.rows.values.first { it.merchant.startsWith("[Carried from Oct26]") }

        // Voiding the ORIGINAL expense still voids the original AND its carried copy
        val voidRes = repo.voidTransaction(c.expenseId, deleteSheetRow = false)
        assertTrue("Voiding original must succeed", voidRes is Result.Success)
        repo.syncPendingTransactions(userInitiated = true)

        assertEquals("Void", cell("Oct26", c.originalRow, "K"))
        assertEquals("Void", cell("Nov26", c.copyRow, "K"))
        val restoredCopy = tDao.getById(copy.id)
        assertEquals(TransactionStatus.VOID.value, restoredCopy?.status)
    }

    private fun setRow(tab: String, row: Int, values: List<Any?>) {
        values.forEachIndexed { idx, v ->
            if (v != null) sheet.setCell(tab, row, idx + 1, v)
        }
    }

    @Test
    fun chainOfTwoOrMoreCopiesIsVoided() = runBlocking {
        val octSerial = DateSerialUtils.toDateSerial(october)
        val origId = "txn_chain_orig"
        val copy1Id = "txn_chain_copy1"
        val copy2Id = "txn_chain_copy2"

        // Set up 2-hop chain on sheet: Oct26 -> Nov26 -> Dec26
        // Oct26: original row (Carried Fwd)
        setRow("Oct26", 4, listOf(
            octSerial, 0.5, "Cash", "Villa", null, "Travel", 1000.0, "Asha", 400.0, 600.0, "Carried Fwd", null
        ))
        sheet.setCell("Oct26", 4, SheetSchemaConstants.columnIndex(SheetSchemaConstants.COL_LETTER_DEBIT_UUID) + 1, origId)

        // Nov26: copy 1 (Carried Fwd)
        setRow("Nov26", 4, listOf(
            octSerial, 0.5, "Cash", "[Carried from Oct26] Villa", null, "Travel", 600.0, "Asha", 0.0, 600.0, "Carried Fwd", null
        ))
        sheet.setCell("Nov26", 4, SheetSchemaConstants.columnIndex(SheetSchemaConstants.COL_LETTER_DEBIT_UUID) + 1, copy1Id)

        // Dec26: copy 2 (Pending)
        setRow("Dec26", 4, listOf(
            octSerial, 0.5, "Cash", "[Carried from Nov26] Villa", null, "Travel", 600.0, "Asha", 0.0, 600.0, "Pending", null
        ))
        sheet.setCell("Dec26", 4, SheetSchemaConstants.columnIndex(SheetSchemaConstants.COL_LETTER_DEBIT_UUID) + 1, copy2Id)

        // Local Room entries
        tDao.insert(com.financeautomation.data.local.entity.TransactionEntity(
            id = origId, timestamp = october, dateSerial = octSerial, timeSerial = 0.5,
            account = "Cash", merchant = "Villa", category = "Travel", totalAmount = 1000.0,
            companions = "Asha", myShare = 400.0, owedToMe = 600.0, status = "Carried Fwd",
            syncState = SyncState.SYNCED.name, reviewState = ReviewState.CONFIRMED.name, sheetRowIndex = 4
        ))
        tDao.insert(com.financeautomation.data.local.entity.TransactionEntity(
            id = copy1Id, timestamp = october, dateSerial = octSerial, timeSerial = 0.5,
            account = "Cash", merchant = "[Carried from Oct26] Villa", category = "Travel", totalAmount = 600.0,
            companions = "Asha", myShare = 0.0, owedToMe = 600.0, status = "Carried Fwd",
            syncState = SyncState.SYNCED.name, reviewState = ReviewState.CONFIRMED.name, sheetRowIndex = 4
        ))
        tDao.insert(com.financeautomation.data.local.entity.TransactionEntity(
            id = copy2Id, timestamp = october, dateSerial = octSerial, timeSerial = 0.5,
            account = "Cash", merchant = "[Carried from Nov26] Villa", category = "Travel", totalAmount = 600.0,
            companions = "Asha", myShare = 0.0, owedToMe = 600.0, status = "Pending",
            syncState = SyncState.SYNCED.name, reviewState = ReviewState.CONFIRMED.name, sheetRowIndex = 4
        ))

        // Void original
        val voidRes = repo.voidTransaction(origId, deleteSheetRow = false)
        assertTrue("Voiding original must succeed", voidRes is Result.Success)
        repo.syncPendingTransactions(userInitiated = true)

        // All 3 rows across the chain must be Void on sheet
        assertEquals("Void", cell("Oct26", 4, "K"))
        assertEquals("Void", cell("Nov26", 4, "K"))
        assertEquals("Void", cell("Dec26", 4, "K"))

        // Owed amounts zeroed out on sheet copies
        assertEquals(0.0, cell("Nov26", 4, "J").toString().toDouble(), 0.001)
        assertEquals(0.0, cell("Dec26", 4, "J").toString().toDouble(), 0.001)

        // Local entries voided
        assertEquals(TransactionStatus.VOID.value, tDao.getById(origId)?.status)
        assertEquals(TransactionStatus.VOID.value, tDao.getById(copy1Id)?.status)
        assertEquals(TransactionStatus.VOID.value, tDao.getById(copy2Id)?.status)
    }

    @Test
    fun partlyRepaidCopyInChainBlocksVoid() = runBlocking {
        val octSerial = DateSerialUtils.toDateSerial(october)
        val origId = "txn_repaid_orig"
        val copy1Id = "txn_repaid_copy1"
        val copy2Id = "txn_repaid_copy2"

        // Set up 2-hop chain where copy 2 was partially repaid (300 instead of 600)
        setRow("Oct26", 4, listOf(
            octSerial, 0.5, "Cash", "Villa", null, "Travel", 1000.0, "Asha", 400.0, 600.0, "Carried Fwd", null
        ))
        sheet.setCell("Oct26", 4, SheetSchemaConstants.columnIndex(SheetSchemaConstants.COL_LETTER_DEBIT_UUID) + 1, origId)

        setRow("Nov26", 4, listOf(
            octSerial, 0.5, "Cash", "[Carried from Oct26] Villa", null, "Travel", 600.0, "Asha", 0.0, 600.0, "Carried Fwd", null
        ))
        sheet.setCell("Nov26", 4, SheetSchemaConstants.columnIndex(SheetSchemaConstants.COL_LETTER_DEBIT_UUID) + 1, copy1Id)

        // Copy 2 was partially repaid: owed is now 300
        setRow("Dec26", 4, listOf(
            octSerial, 0.5, "Cash", "[Carried from Nov26] Villa", null, "Travel", 600.0, "Asha", 0.0, 300.0, "Pending", null
        ))
        sheet.setCell("Dec26", 4, SheetSchemaConstants.columnIndex(SheetSchemaConstants.COL_LETTER_DEBIT_UUID) + 1, copy2Id)

        tDao.insert(com.financeautomation.data.local.entity.TransactionEntity(
            id = origId, timestamp = october, dateSerial = octSerial, timeSerial = 0.5,
            account = "Cash", merchant = "Villa", category = "Travel", totalAmount = 1000.0,
            companions = "Asha", myShare = 400.0, owedToMe = 600.0, status = "Carried Fwd",
            syncState = SyncState.SYNCED.name, reviewState = ReviewState.CONFIRMED.name, sheetRowIndex = 4
        ))

        val beforeOct = cell("Oct26", 4, "K")
        val beforeNov = cell("Nov26", 4, "K")
        val beforeDec = cell("Dec26", 4, "K")

        repo.voidTransaction(origId, deleteSheetRow = false)
        repo.syncPendingTransactions(userInitiated = true)

        // The void must be blocked: sheet stays untouched
        assertEquals(beforeOct, cell("Oct26", 4, "K"))
        assertEquals(beforeNov, cell("Nov26", 4, "K"))
        assertEquals(beforeDec, cell("Dec26", 4, "K"))
    }

    @Test
    fun afterwardsNewCarryForwardDoesNotBringVoidedDebtBack() = runBlocking {
        val c = carriedSplit()
        repo.voidTransaction(c.expenseId, deleteSheetRow = false)
        repo.syncPendingTransactions(userInitiated = true)

        assertEquals("Void", cell("Oct26", c.originalRow, "K"))
        assertEquals("Void", cell("Nov26", c.copyRow, "K"))

        // Run carry forward from Nov26 into Dec26 using CarryForwardUseCase directly
        val snap = (sheet.client().readLedgerSnapshot("test_sheet_id") as Result.Success).data
        val novTab = snap.monthTabs.first { it.tabName == "Nov26" }

        val novDebits = novTab.debits.map {
            com.financeautomation.domain.model.LedgerDebit(
                tab = "Nov26", row = it.rowNumber, uuid = it.uuid, dateSerial = it.dateSerial,
                timeSerial = it.timeSerial, account = it.account, item = it.description,
                tripTag = it.tripTag, category = it.category, total = it.totalAmount,
                companions = it.companions, myShare = it.myShare, owed = it.owedToMe, status = it.status
            )
        }
        val result = com.financeautomation.domain.usecase.CarryForwardUseCase()(
            targetTab = "Dec26",
            sourceTab = "Nov26",
            targetDebits = emptyList(),
            targetPayables = emptyList(),
            sourceDebits = novDebits,
            sourcePayables = emptyList()
        )

        // The voided debt must NOT be carried forward into Dec26!
        assertTrue("No appends should be created for voided debt", result.plan.appends.isEmpty())
        assertTrue("No edits should be created for voided debt", result.plan.edits.isEmpty())
    }
}
