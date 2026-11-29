package com.financeautomation.data.repository

import com.financeautomation.core.constants.SheetSchemaConstants
import com.financeautomation.core.model.Result
import com.financeautomation.core.utils.Diagnostics
import com.financeautomation.core.utils.isFuture
import com.financeautomation.core.utils.TimeGuardConstants
import com.financeautomation.core.model.ReviewState
import com.financeautomation.core.model.SyncState
import com.financeautomation.core.model.TransactionStatus
import com.financeautomation.core.utils.DateSerialUtils
import com.financeautomation.core.utils.SyncErrorKind
import com.financeautomation.data.local.dao.InflowDao
import com.financeautomation.data.local.dao.LineageDao
import com.financeautomation.data.local.dao.PayableDao
import com.financeautomation.data.local.dao.SyncQueueDao
import com.financeautomation.data.local.dao.TransactionDao
import com.financeautomation.data.local.dao.getByTabAndSheetRowIndex
import com.financeautomation.data.local.FinanceDatabase
import androidx.room.withTransaction
import com.financeautomation.data.local.entity.InflowEntity
import com.financeautomation.data.local.entity.PayableEntity
import com.financeautomation.data.local.entity.SyncQueueEntity
import com.financeautomation.data.remote.PendingExpenseEditJsonAdapter
import com.financeautomation.domain.model.EditBlockReason
import com.financeautomation.domain.model.EditBlockedException
import com.financeautomation.domain.usecase.ExpenseRow
import com.financeautomation.domain.usecase.ExpenseUpdateMerge
import com.financeautomation.domain.usecase.PendingExpenseEdit
import com.financeautomation.data.local.entity.TransactionEntity
import com.financeautomation.data.remote.AccountingPlanJsonAdapter
import com.financeautomation.data.remote.AccountingRequestJsonAdapter
import com.financeautomation.data.remote.AccountingSyncExecutor
import com.financeautomation.data.remote.GoogleDriveApiException
import com.financeautomation.data.remote.GoogleSheetsClient
import com.financeautomation.data.remote.LedgerWorkbookSnapshot
import com.financeautomation.data.remote.MonthTabSnapshot
import com.financeautomation.data.remote.SheetsReadGate
import com.financeautomation.data.remote.isRetryable
import com.financeautomation.data.remote.isRunWideBackoff
import com.financeautomation.data.remote.SheetPayloadMapper
import com.financeautomation.data.remote.WorkbookResolver
import com.financeautomation.domain.model.AccountingPlan
import com.financeautomation.domain.model.CarryForwardRequest
import com.financeautomation.domain.model.CellEdit
import com.financeautomation.domain.model.LedgerDebit
import com.financeautomation.domain.model.LedgerPayable
import com.financeautomation.domain.model.LogCreditRequest
import com.financeautomation.domain.model.LogPayableRequest
import com.financeautomation.domain.model.LogRepaymentRequest
import com.financeautomation.domain.model.NewRow
import com.financeautomation.domain.model.ReconcileOutcome
import com.financeautomation.domain.model.TableType
import com.financeautomation.domain.model.Transaction
import com.financeautomation.domain.model.YearCloseRequest
import com.financeautomation.domain.repository.AccountRepository
import com.financeautomation.domain.repository.CategoryRepository
import com.financeautomation.domain.repository.PreferencesRepository
import com.financeautomation.domain.repository.TransactionRepository
import com.financeautomation.domain.usecase.CalculateSplitUseCase
import com.financeautomation.domain.usecase.NettingUseCase
import com.financeautomation.domain.usecase.SyncConfigUseCase
import com.financeautomation.domain.usecase.VoidTransactionUseCase
import com.financeautomation.domain.utils.AccountingUtils
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.ZonedDateTime
import java.util.Locale

/**
 * Production implementation of [TransactionRepository] backed by Room SQLite database,
 * [SyncQueueDao] for offline resilience, and [GoogleSheetsClient] for cloud synchronization.
 */
class TransactionRepositoryImpl(
    private val transactionDao: TransactionDao? = null,
    private val syncQueueDao: SyncQueueDao? = null,
    private val transactionDaoProvider: (suspend () -> TransactionDao)? = null,
    private val syncQueueDaoProvider: (suspend () -> SyncQueueDao)? = null,
    private val payableDao: PayableDao? = null,
    private val payableDaoProvider: (suspend () -> PayableDao)? = null,
    private val lineageDao: LineageDao? = null,
    private val lineageDaoProvider: (suspend () -> LineageDao)? = null,
    private val inflowDao: InflowDao? = null,
    private val inflowDaoProvider: (suspend () -> InflowDao)? = null,
    private val databaseProvider: (suspend () -> FinanceDatabase)? = null,
    private val googleSheetsClient: GoogleSheetsClient? = null,
    private val preferencesRepository: PreferencesRepository? = null,
    private val workbookResolver: WorkbookResolver? = null,
    private val accountRepository: AccountRepository? = null,
    private val categoryRepository: CategoryRepository? = null,
    private val syncConfigUseCase: SyncConfigUseCase? = null,
    private val calculateSplitUseCase: CalculateSplitUseCase = CalculateSplitUseCase(),
    private val nettingUseCase: NettingUseCase = NettingUseCase(),
    private val voidTransactionUseCase: VoidTransactionUseCase = VoidTransactionUseCase(),
    val accountingSyncExecutor: AccountingSyncExecutor,
    var onTriggerSync: (() -> Unit)? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val readGate: SheetsReadGate = SheetsReadGate(),
    /** Drive modified time of a spreadsheet; lets an idle sync skip the full read when nothing changed. */
    private val modifiedTimeProvider: (suspend (String) -> Result<String?>)? = null,
    private val clock: () -> Long = System::currentTimeMillis,
    private val subscriptionsSheetSyncCoordinator: com.financeautomation.data.remote.SubscriptionsSheetSyncCoordinator? = null,
    private val tripsSheetSyncCoordinator: com.financeautomation.data.remote.TripsSheetSyncCoordinator? = null,
    private val subscriptionsSheetSyncCoordinatorProvider: (() -> com.financeautomation.data.remote.SubscriptionsSheetSyncCoordinator)? = null,
    private val tripsSheetSyncCoordinatorProvider: (() -> com.financeautomation.data.remote.TripsSheetSyncCoordinator)? = null,
    private val subscriptionCycleDao: com.financeautomation.data.local.dao.SubscriptionCycleDao? = null
) : TransactionRepository {

    constructor(
        transactionDao: TransactionDao,
        syncQueueDao: SyncQueueDao,
        payableDao: PayableDao? = null,
        lineageDao: LineageDao? = null,
        inflowDao: InflowDao? = null,
        googleSheetsClient: GoogleSheetsClient? = null,
        preferencesRepository: PreferencesRepository? = null,
        workbookResolver: WorkbookResolver? = null,
        accountRepository: AccountRepository? = null,
        categoryRepository: CategoryRepository? = null,
        syncConfigUseCase: SyncConfigUseCase? = null,
        calculateSplitUseCase: CalculateSplitUseCase = CalculateSplitUseCase(),
        nettingUseCase: NettingUseCase = NettingUseCase(),
        voidTransactionUseCase: VoidTransactionUseCase = VoidTransactionUseCase(),
        accountingSyncExecutor: AccountingSyncExecutor,
        onTriggerSync: (() -> Unit)? = null,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        readGate: SheetsReadGate = SheetsReadGate(),
        modifiedTimeProvider: (suspend (String) -> Result<String?>)? = null,
        clock: () -> Long = System::currentTimeMillis,
        subscriptionsSheetSyncCoordinator: com.financeautomation.data.remote.SubscriptionsSheetSyncCoordinator? = null,
        tripsSheetSyncCoordinator: com.financeautomation.data.remote.TripsSheetSyncCoordinator? = null,
        subscriptionCycleDao: com.financeautomation.data.local.dao.SubscriptionCycleDao? = null
    ) : this(
        transactionDao = transactionDao,
        syncQueueDao = syncQueueDao,
        transactionDaoProvider = null,
        syncQueueDaoProvider = null,
        payableDao = payableDao,
        payableDaoProvider = null,
        lineageDao = lineageDao,
        lineageDaoProvider = null,
        inflowDao = inflowDao,
        inflowDaoProvider = null,
        databaseProvider = null,
        googleSheetsClient = googleSheetsClient,
        preferencesRepository = preferencesRepository,
        workbookResolver = workbookResolver,
        accountRepository = accountRepository,
        categoryRepository = categoryRepository,
        syncConfigUseCase = syncConfigUseCase,
        calculateSplitUseCase = calculateSplitUseCase,
        nettingUseCase = nettingUseCase,
        voidTransactionUseCase = voidTransactionUseCase,
        accountingSyncExecutor = accountingSyncExecutor,
        onTriggerSync = onTriggerSync,
        ioDispatcher = ioDispatcher,
        readGate = readGate,
        modifiedTimeProvider = modifiedTimeProvider,
        clock = clock,
        subscriptionsSheetSyncCoordinator = subscriptionsSheetSyncCoordinator,
        tripsSheetSyncCoordinator = tripsSheetSyncCoordinator,
        subscriptionsSheetSyncCoordinatorProvider = null,
        tripsSheetSyncCoordinatorProvider = null,
        subscriptionCycleDao = subscriptionCycleDao
    )

    private fun resolveSubscriptionsSheetSyncCoordinator(): com.financeautomation.data.remote.SubscriptionsSheetSyncCoordinator? =
        subscriptionsSheetSyncCoordinator ?: subscriptionsSheetSyncCoordinatorProvider?.invoke()

    private fun resolveTripsSheetSyncCoordinator(): com.financeautomation.data.remote.TripsSheetSyncCoordinator? =
        tripsSheetSyncCoordinator ?: tripsSheetSyncCoordinatorProvider?.invoke()

    internal val syncMutex = Mutex()

    private class SyncLockHolder : kotlin.coroutines.AbstractCoroutineContextElement(SyncLockHolder) {
        companion object Key : kotlin.coroutines.CoroutineContext.Key<SyncLockHolder>
    }

    private suspend fun <T> withSyncLock(block: suspend () -> T): T {
        return if (kotlin.coroutines.coroutineContext[SyncLockHolder] != null) {
            block()
        } else {
            syncMutex.withLock {
                kotlinx.coroutines.withContext(SyncLockHolder()) {
                    block()
                }
            }
        }
    }

    private suspend fun findDebitRow(
        spreadsheetId: String,
        tabName: String,
        uuid: String,
        checkV1Fallback: Boolean = true
    ): Result<Int?> {
        val client = googleSheetsClient ?: return Result.Error(IllegalStateException("GoogleSheetsClient unavailable"))
        val res = client.findRowByUuid(spreadsheetId, tabName, SheetSchemaConstants.COL_LETTER_DEBIT_UUID, uuid)
        if (res is Result.Success && res.data != null) return res
        if (res is Result.Error || !checkV1Fallback) return res
        // Fallback for legacy 31-column V1 tabs
        return client.findRowByUuid(spreadsheetId, tabName, SheetSchemaConstants.COL_LETTER_DEBIT_UUID_V1, uuid)
    }

    private suspend fun findPayableRowAndTab(
        spreadsheetId: String,
        preferredTab: String,
        uuid: String
    ): Result<Pair<String, Int>?> {
        val client = googleSheetsClient ?: return Result.Error(IllegalStateException("No GoogleSheetsClient"))
        if (preferredTab.isNotBlank()) {
            val r = client.findRowByUuid(spreadsheetId, preferredTab, SheetSchemaConstants.COL_LETTER_PAYABLE_UUID, uuid)
            if (r is Result.Error) return Result.Error(r.exception)
            if (r is Result.Success && r.data != null) {
                val row = r.data
                val check = client.getCellString(spreadsheetId, preferredTab, "${SheetSchemaConstants.COL_LETTER_PAYABLE_UUID}$row")
                if (check is Result.Error) return Result.Error(check.exception)
                if (check is Result.Success && check.data.equals(uuid, ignoreCase = true)) {
                    return Result.Success(preferredTab to row)
                }
            }
            val rV1 = client.findRowByUuid(spreadsheetId, preferredTab, SheetSchemaConstants.COL_LETTER_PAYABLE_UUID_V1, uuid)
            if (rV1 is Result.Error) return Result.Error(rV1.exception)
            if (rV1 is Result.Success && rV1.data != null) {
                val row = rV1.data
                val check = client.getCellString(spreadsheetId, preferredTab, "${SheetSchemaConstants.COL_LETTER_PAYABLE_UUID_V1}$row")
                if (check is Result.Error) return Result.Error(check.exception)
                if (check is Result.Success && check.data.equals(uuid, ignoreCase = true)) {
                    return Result.Success(preferredTab to row)
                }
            }
        }
        val tabsRes = client.getSheetTabsWithIds(spreadsheetId)
        if (tabsRes is Result.Error) return Result.Error(tabsRes.exception)
        if (tabsRes is Result.Success) {
            for (tab in tabsRes.data.keys.filter { it != preferredTab && MONTH_TAB_PATTERN.matches(it) }) {
                val r = client.findRowByUuid(spreadsheetId, tab, SheetSchemaConstants.COL_LETTER_PAYABLE_UUID, uuid)
                if (r is Result.Error) return Result.Error(r.exception)
                if (r is Result.Success && r.data != null) {
                    val row = r.data
                    val check = client.getCellString(spreadsheetId, tab, "${SheetSchemaConstants.COL_LETTER_PAYABLE_UUID}$row")
                    if (check is Result.Error) return Result.Error(check.exception)
                    if (check is Result.Success && check.data.equals(uuid, ignoreCase = true)) {
                        return Result.Success(tab to row)
                    }
                }
                val rV1 = client.findRowByUuid(spreadsheetId, tab, SheetSchemaConstants.COL_LETTER_PAYABLE_UUID_V1, uuid)
                if (rV1 is Result.Error) return Result.Error(rV1.exception)
                if (rV1 is Result.Success && rV1.data != null) {
                    val row = rV1.data
                    val check = client.getCellString(spreadsheetId, tab, "${SheetSchemaConstants.COL_LETTER_PAYABLE_UUID_V1}$row")
                    if (check is Result.Error) return Result.Error(check.exception)
                    if (check is Result.Success && check.data.equals(uuid, ignoreCase = true)) {
                        return Result.Success(tab to row)
                    }
                }
            }
        }
        return Result.Success(null)
    }

    private fun PayableEntity.toCandidate(): com.financeautomation.domain.usecase.PayableCandidate =
        com.financeautomation.domain.usecase.PayableCandidate(
            uuid = uuid,
            paidBy = paidBy,
            whatFor = whatFor,
            amountIOwe = amountIOwe,
            repaymentStatus = repaymentStatus,
            dateIncurredSerial = dateIncurredSerial,
            timeSerial = timeSerial,
            tabName = tabName,
            sheetRowIndex = sheetRowIndex
        )

    /** The queued "Friend paid for me" delivery of an expense, matched by the ids in the request, never by text. */
    private fun queuedPayableFor(expenseId: String, queue: List<SyncQueueEntity>): SyncQueueEntity? {
        val linkedId = AccountingUtils.linkedPayableIdForExpense(expenseId)
        return queue.firstOrNull { item ->
            item.operationType == SyncQueueEntity.OP_LOG_PAYABLE && (
                item.transactionId == linkedId ||
                    runCatching {
                        AccountingRequestJsonAdapter.payableRequestFromJson(item.payloadJson).transactionId
                    }.getOrNull() == expenseId
                )
        }
    }

    /** True when the stored plan of a friend paid delivery offsets part or all of the debt. */
    private fun deliveryNetsDebt(item: SyncQueueEntity, expenseTotal: Double): Boolean {
        val planJson = item.planJson ?: return false
        val cells = AccountingPlanJsonAdapter.fromJson(planJson).appends
            .firstOrNull { it.table == TableType.PAYABLE }?.cells ?: return false
        val amount = cells.getOrNull(4)?.toString()?.toDoubleOrNull()
        val status = cells.getOrNull(6)?.toString().orEmpty()
        return status.equals("Repaid", ignoreCase = true) || (amount != null && amount < expenseTotal - 0.01)
    }

    /** A debt as the sheet holds it now. */
    private class SheetDebt(
        val candidate: com.financeautomation.domain.usecase.PayableCandidate,
        val tab: String,
        val row: Int,
        val isV1: Boolean
    )

    private sealed interface VoidDelivery {
        /** The sheet now agrees with the void. [debtIds] are the local debts that follow the expense. */
        class Done(
            val wrote: Boolean,
            val debtIds: Set<String>,
            val row: Int?,
            val copyExpenseIds: Set<String> = emptySet()
        ) : VoidDelivery
        class Blocked(
            val reason: com.financeautomation.domain.model.VoidDecision.BlockReason,
            val debt: SheetDebt?,
            val debit: com.financeautomation.data.remote.LedgerDebitRow? = null
        ) : VoidDelivery
        class Failed(val error: Throwable) : VoidDelivery
    }

    private class SheetStepFailed(val error: Throwable) : Exception()

    /** Any sheet call of a void that does not succeed ends the attempt before anything else happens. */
    private fun <T> Result<T>.orFail(): T = when (this) {
        is Result.Success -> this.data
        is Result.Error -> throw SheetStepFailed(this.exception)
        is Result.Loading -> throw SheetStepFailed(java.io.IOException("Sheet call did not finish"))
    }

    private fun com.financeautomation.data.remote.LedgerPayableRow.toCandidate(
        tab: String
    ) = com.financeautomation.domain.usecase.PayableCandidate(
        uuid = uuid.orEmpty(),
        paidBy = paidBy,
        whatFor = whatFor,
        amountIOwe = amountIOwe,
        repaymentStatus = repaymentStatus,
        dateIncurredSerial = dateIncurredSerial,
        timeSerial = timeSerial,
        tabName = tab,
        sheetRowIndex = rowNumber
    )

    private suspend fun payableRowIsV1(
        sheets: GoogleSheetsClient,
        spreadsheetId: String,
        tab: String,
        row: Int,
        uuid: String
    ): Boolean = if (uuid.isNotBlank()) {
        sheets.getCellString(spreadsheetId, tab, "${SheetSchemaConstants.COL_LETTER_PAYABLE_UUID_V1}$row").orFail()
            .equals(uuid, ignoreCase = true)
    } else {
        !sheets.getCellString(spreadsheetId, tab, "L3").orFail().equals("Note", ignoreCase = true)
    }

    private suspend fun readSheetDebt(
        sheets: GoogleSheetsClient,
        spreadsheetId: String,
        tab: String,
        row: Int,
        uuid: String
    ): SheetDebt {
        val isV1 = payableRowIsV1(sheets, spreadsheetId, tab, row, uuid)
        val range = if (isV1) "'$tab'!V$row:AB$row" else "'$tab'!W$row:AC$row"
        val cells = sheets.getRangeValuesRaw(spreadsheetId, range).orFail().firstOrNull().orEmpty()
        fun text(index: Int) = cells.getOrNull(index)?.toString().orEmpty()
        fun number(index: Int) = text(index).replace(",", "").toDoubleOrNull()
        val candidate = com.financeautomation.domain.usecase.PayableCandidate(
            uuid = uuid,
            paidBy = text(2),
            whatFor = text(3),
            amountIOwe = number(4) ?: 0.0,
            repaymentStatus = text(6),
            dateIncurredSerial = number(0)?.toInt(),
            timeSerial = number(1),
            tabName = tab,
            sheetRowIndex = row
        )
        return SheetDebt(candidate, tab, row, isV1)
    }

    /**
     * Delivers one expense void. The sheet is the source of truth: the rows are found by id on every attempt, the
     * all or nothing decision is made again from what the sheet holds now, and any failed or partial read ends the
     * attempt with nothing written.
     */
    private suspend fun deliverVoid(
        sheets: GoogleSheetsClient,
        spreadsheetId: String,
        tabName: String,
        txn: Transaction,
        req: com.financeautomation.domain.model.VoidExpenseRequest
    ): VoidDelivery = try {
        checkAndWriteVoid(sheets, spreadsheetId, tabName, txn, req)
    } catch (e: SheetStepFailed) {
        VoidDelivery.Failed(e.error)
    }

    private fun isCarriedStatus(status: String?): Boolean = status.equals("Carried Fwd", ignoreCase = true)

    private fun com.financeautomation.data.remote.LedgerPayableRow.toChainRow(tab: String) =
        com.financeautomation.domain.usecase.ChainRow(
            uuid = uuid.orEmpty(), tab = tab, row = rowNumber, text = whatFor, party = paidBy,
            dateSerial = dateIncurredSerial, timeSerial = timeSerial, amount = amountIOwe,
            status = repaymentStatus, repaidDateSerial = dateRepaidSerial
        )

    private fun com.financeautomation.data.remote.LedgerDebitRow.toChainRow(tab: String) =
        com.financeautomation.domain.usecase.ChainRow(
            uuid = uuid.orEmpty(), tab = tab, row = rowNumber, text = description, party = companions,
            dateSerial = dateSerial, timeSerial = timeSerial, amount = owedToMe, status = status
        )

    private fun com.financeautomation.domain.usecase.PayableCandidate.toChainRow() =
        com.financeautomation.domain.usecase.ChainRow(
            uuid = uuid, tab = tabName.orEmpty(), row = sheetRowIndex ?: 0, text = whatFor, party = paidBy,
            dateSerial = dateIncurredSerial, timeSerial = timeSerial, amount = amountIOwe, status = repaymentStatus
        )

    /**
     * What this device's own debts say about a carried debt when the void is asked for. A debt it can see was repaid
     * or offset blocks at once. When it cannot tell, the sheet decides at delivery.
     */
    private fun localCarriedDebt(
        candidate: com.financeautomation.domain.usecase.PayableCandidate,
        local: List<PayableEntity>,
        expenseTotal: Double
    ): com.financeautomation.domain.usecase.CarriedResolution {
        val rows = local.filter { it.uuid != candidate.uuid }
            .map { it.toCandidate().toChainRow().copy(repaidDateSerial = it.dateRepaidSerial) }
        val seen = com.financeautomation.domain.usecase.CarriedDebtChain.resolve(candidate.toChainRow(), rows, expenseTotal)
        return if (seen == com.financeautomation.domain.usecase.CarriedResolution.Unknown) {
            com.financeautomation.domain.usecase.CarriedResolution.Untouched(emptyList())
        } else {
            seen
        }
    }

    /** True when this device can see that the carried receivable of [expense] was repaid or offset. */
    private suspend fun carriedReceivableSeenTouched(expense: TransactionEntity): Boolean {
        if (kotlin.math.abs(expense.owedToMe - (expense.totalAmount - expense.myShare)) >= 0.02) return true
        val original = expense.toDomain()
        val copies = resolveTransactionDao().getTransactionsFlow().first().map { it.toDomain() }
            .filter { com.financeautomation.domain.usecase.CarriedCopies.isCopy(it) && it.status != TransactionStatus.VOID }
        val live = com.financeautomation.domain.usecase.CarriedCopies.chains(listOf(original), copies)
            .getValue(original.id).lastOrNull() ?: return false
        return live.status == TransactionStatus.SETTLED ||
            (live.status == TransactionStatus.PENDING && kotlin.math.abs(live.owedToMe - original.owedToMe) >= 0.01)
    }

    private suspend fun debitRowIsV1(
        sheets: GoogleSheetsClient,
        spreadsheetId: String,
        tab: String,
        row: Int,
        uuid: String
    ): Boolean = if (uuid.isNotBlank()) {
        sheets.getCellString(spreadsheetId, tab, "${SheetSchemaConstants.COL_LETTER_DEBIT_UUID_V1}$row").orFail()
            .equals(uuid, ignoreCase = true)
    } else {
        !sheets.getCellString(spreadsheetId, tab, "L3").orFail().equals("Note", ignoreCase = true)
    }

    private fun checkCarriedCopyRefusal(txn: Transaction): com.financeautomation.domain.model.VoidBlockedException? {
        if (com.financeautomation.domain.usecase.CarriedCopies.isCopy(txn) &&
            (txn.owedToMe > 0.0 || (txn.companions.isNotBlank() && !txn.companions.equals("Personal", ignoreCase = true)))
        ) {
            val sourceMonth = com.financeautomation.domain.usecase.CarriedCopies.sourceTabName(txn.merchant)
            val reason = com.financeautomation.domain.model.VoidDecision.BlockReason.CARRIED_COPY
            lastVoidBlockReasonHolder = reason
            lastVoidBlockedSourceMonthHolder = sourceMonth
            val msg = if (sourceMonth != null) {
                "This is a carried copy of a debt from $sourceMonth. Void the original entry in $sourceMonth instead."
            } else {
                "This is a carried copy of a debt from an earlier month. Void the original entry there instead."
            }
            return com.financeautomation.domain.model.VoidBlockedException(reason, sourceMonth, msg)
        }
        return null
    }

    private suspend fun checkAndWriteVoid(
        sheets: GoogleSheetsClient,
        spreadsheetId: String,
        tabName: String,
        txn: Transaction,
        req: com.financeautomation.domain.model.VoidExpenseRequest
    ): VoidDelivery {
        checkCarriedCopyRefusal(txn)?.let { return VoidDelivery.Failed(it) }

        // 1. Where the expense row is now
        var voidSpreadsheetId = spreadsheetId
        var voidTab = tabName
        var targetRow: Int? = null
        val cachedRow = txn.sheetRowIndex
        if (cachedRow != null && cachedRow >= 4) {
            for (column in listOf(SheetSchemaConstants.COL_LETTER_DEBIT_UUID, SheetSchemaConstants.COL_LETTER_DEBIT_UUID_V1)) {
                if (sheets.getCellString(spreadsheetId, tabName, "$column$cachedRow").orFail().equals(txn.id, ignoreCase = true)) {
                    targetRow = cachedRow
                    break
                }
            }
        }
        if (targetRow == null) targetRow = findDebitRow(spreadsheetId, tabName, txn.id).orFail()
        if (targetRow == null) {
            // Not in the computed month tab: the date may have been edited across a month. Look in every month tab.
            val tabs = sheets.getSheetTabsWithIds(spreadsheetId).orFail().keys
            for (other in tabs.filter { it != tabName && MONTH_TAB_PATTERN.matches(it) }) {
                val found = findDebitRow(spreadsheetId, other, txn.id).orFail()
                if (found != null) {
                    voidTab = other
                    targetRow = found
                    break
                }
            }
        }
        if (targetRow == null) {
            // An excess row dated last year but stored in the new year's workbook: check next year's workbook
            val txnYear = Instant.ofEpochMilli(txn.timestamp).atZone(sheetTimeZone).year
            val nextYear = txnYear + 1
            var nextId = preferencesRepository?.getSpreadsheetIdForYearSync(nextYear)
            if (nextId.isNullOrBlank()) {
                val foundNext = workbookResolver?.findExisting(nextYear)
                nextId = foundNext?.orFail()
            }
            if (!nextId.isNullOrBlank()) {
                val nextTabs = sheets.getSheetTabsWithIds(nextId).orFail().keys
                for (other in nextTabs.filter { MONTH_TAB_PATTERN.matches(it) }) {
                    val found = findDebitRow(nextId, other, txn.id).orFail()
                    if (found != null) {
                        voidSpreadsheetId = nextId
                        voidTab = other
                        targetRow = found
                        break
                    }
                }
            }
        }
        val debitIsV1 = targetRow != null &&
            sheets.getCellString(voidSpreadsheetId, voidTab, "${SheetSchemaConstants.COL_LETTER_DEBIT_UUID_V1}$targetRow")
                .orFail().equals(txn.id, ignoreCase = true)

        // 2. What that tab holds now. A friend paid expense and its debt are written to the same tab.
        val snapshot = sheets.readLedgerSnapshot(voidSpreadsheetId) { it.equals(voidTab, ignoreCase = true) }.orFail()
        if (!snapshot.isComplete) {
            return VoidDelivery.Failed(java.io.IOException("The sheet read was incomplete; the void was not applied"))
        }
        val month = snapshot.monthTabs.firstOrNull { it.tabName.equals(voidTab, ignoreCase = true) }
        val sheetDebit = month?.debits?.firstOrNull { it.uuid.equals(txn.id, ignoreCase = true) }
        val expenseTotal = sheetDebit?.totalAmount?.takeIf { it > 0.0 }
            ?: req.prior?.totalAmount?.takeIf { it > 0.0 }
            ?: txn.totalAmount

        // 3. The debt: by its id first, then the rows of the tab
        var exact: SheetDebt? = null
        val linkedIds = listOfNotNull(req.linkedPayableId, AccountingUtils.linkedPayableIdForExpense(txn.id)).distinct()
        for (payId in linkedIds) {
            val inTab = month?.payables?.firstOrNull { it.uuid.equals(payId, ignoreCase = true) }
            if (inTab != null) {
                val isV1 = payableRowIsV1(sheets, voidSpreadsheetId, voidTab, inTab.rowNumber, payId)
                exact = SheetDebt(inTab.toCandidate(voidTab), voidTab, inTab.rowNumber, isV1)
                break
            }
            // Other tabs are searched only for a debt this device saw for the expense when the void was asked for
            if (payId == req.linkedPayableId) {
                val found = findPayableRowAndTab(voidSpreadsheetId, voidTab, payId).orFail()
                if (found != null) {
                    exact = readSheetDebt(sheets, voidSpreadsheetId, found.first, found.second, payId)
                    break
                }
            }
        }
        val tabDebts = month?.payables.orEmpty()
        // A carried debt lives on in later tabs, which are then read too.
        // Across years, next year's workbook is read if the debt reaches December.
        val wasReceivableCarried = isCarriedStatus(sheetDebit?.status) ||
            (sheetDebit?.status.equals("Void", ignoreCase = true) && isCarriedStatus(req.prior?.status))
        val wasDebtCarried = isCarriedStatus(exact?.candidate?.repaymentStatus) ||
            (exact?.candidate?.repaymentStatus.equals("Void", ignoreCase = true) && isCarriedStatus(req.prior?.debtStatus)) ||
            tabDebts.any { isCarriedStatus(it.repaymentStatus) }
        val goneAfterCarry = targetRow == null && isCarriedStatus(req.prior?.status)
        val voidKey = com.financeautomation.data.remote.AccountingSyncExecutor.parseMonthKey(voidTab)
        val laterMonths = if ((wasReceivableCarried || wasDebtCarried || goneAfterCarry) && voidKey != null) {
            val later = sheets.readLedgerSnapshot(voidSpreadsheetId) { tab ->
                val key = com.financeautomation.data.remote.AccountingSyncExecutor.parseMonthKey(tab)
                key != null && key >= voidKey
            }.orFail()
            if (!later.isComplete) {
                return VoidDelivery.Failed(java.io.IOException("The sheet read was incomplete; the void was not applied"))
            }
            later.monthTabs
        } else {
            emptyList()
        }

        val reachesNextYear = voidKey != null && (wasReceivableCarried || wasDebtCarried || goneAfterCarry) && (
            (voidKey % 12 == 11) || laterMonths.any { m ->
                val k = com.financeautomation.data.remote.AccountingSyncExecutor.parseMonthKey(m.tabName)
                k != null && k % 12 == 11 && (
                    m.debits.any { isCarriedStatus(it.status) || (it.status.equals("Void", ignoreCase = true) && it.description.startsWith("[Void] [Carried from")) } ||
                    m.payables.any { isCarriedStatus(it.repaymentStatus) || (it.repaymentStatus.equals("Void", ignoreCase = true) && it.whatFor.startsWith("[Void] [Carried from")) }
                )
            }
        )

        var nextSpreadsheetId: String? = null
        var nextSnap: LedgerWorkbookSnapshot? = null
        if (reachesNextYear) {
            val nextYear = (voidKey!! / 12) + 1
            var nextId = preferencesRepository?.getSpreadsheetIdForYearSync(nextYear)
            if (nextId.isNullOrBlank()) {
                val foundNext = workbookResolver?.findExisting(nextYear)
                nextId = foundNext?.orFail()
            }
            if (!nextId.isNullOrBlank()) {
                nextSpreadsheetId = nextId
                val snap = sheets.readLedgerSnapshot(nextId).orFail()
                if (!snap.isComplete) {
                    return VoidDelivery.Failed(java.io.IOException("The sheet read was incomplete; the void was not applied"))
                }
                nextSnap = snap
            }
        }

        val allLaterMonths = if (nextSnap != null) {
            laterMonths + nextSnap.monthTabs
        } else {
            laterMonths
        }
        val laterDebts = allLaterMonths.flatMap { m -> m.payables.map { it.toChainRow(m.tabName) } }
        val laterDebits = allLaterMonths.flatMap { m -> m.debits.map { it.toChainRow(m.tabName) } }

        fun workbookForTab(tab: String): String {
            if (nextSpreadsheetId != null && nextSnap?.monthTabs?.any { it.tabName.equals(tab, ignoreCase = true) } == true) {
                return nextSpreadsheetId
            }
            return voidSpreadsheetId
        }

        val decision = com.financeautomation.domain.usecase.VoidDecisionEngine.decide(
            expenseTotal = expenseTotal,
            expenseId = txn.id,
            merchant = (sheetDebit?.description?.takeIf { it.isNotBlank() }
                ?: req.prior?.merchant?.takeIf { it.isNotBlank() }
                ?: txn.merchant).removePrefix("[Void] "),
            account = sheetDebit?.account?.takeIf { it.isNotBlank() } ?: txn.account,
            dateSerial = sheetDebit?.dateSerial ?: txn.dateSerial,
            timeSerial = sheetDebit?.timeSerial ?: txn.timeSerial,
            exactLinkedPayable = exact?.candidate,
            allPayableCandidates = tabDebts.map { it.toCandidate(voidTab) },
            category = sheetDebit?.category?.takeIf { it.isNotBlank() } ?: txn.category,
            carried = { candidate ->
                com.financeautomation.domain.usecase.CarriedDebtChain.resolve(
                    candidate.toChainRow(), laterDebts, expenseTotal
                )
            }
        )
        if (decision is com.financeautomation.domain.model.VoidDecision.Block) {
            return VoidDelivery.Blocked(decision.reason, exact, sheetDebit)
        }
        // A sheet row without an id (imported under a "sheet_" id) cannot be found to be voided. Voiding its debt
        // alone would leave the expense live, so neither is touched.
        if (targetRow == null && txn.id.startsWith("sheet_") &&
            decision is com.financeautomation.domain.model.VoidDecision.VoidBoth
        ) {
            return VoidDelivery.Blocked(com.financeautomation.domain.model.VoidDecision.BlockReason.AMBIGUOUS_DEBT_MATCH, exact, sheetDebit)
        }
        val debtToVoid: SheetDebt? = if (decision is com.financeautomation.domain.model.VoidDecision.VoidBoth) {
            exact ?: tabDebts.first { it.rowNumber == decision.sheetRowIndex }.let { row ->
                val isV1 = payableRowIsV1(sheets, voidSpreadsheetId, voidTab, row.rowNumber, row.uuid.orEmpty())
                SheetDebt(row.toCandidate(voidTab), voidTab, row.rowNumber, isV1)
            }
        } else {
            null
        }
        // A split expense whose receivable was carried is voided only together with the copy the friend still owes on
        var receivableCopies = emptyList<com.financeautomation.domain.usecase.ChainRow>()
        if (wasReceivableCarried && sheetDebit != null) {
            val isAlreadyVoid = sheetDebit.status.equals("Void", ignoreCase = true)
            val owed = if (isAlreadyVoid && req.prior?.owedToMe != null) {
                req.prior.owedToMe
            } else {
                sheetDebit.owedToMe
            }
            val origTotal = if (isAlreadyVoid && req.prior?.totalAmount != null) {
                req.prior.totalAmount
            } else {
                sheetDebit.totalAmount
            }
            val origMyShare = if (isAlreadyVoid && req.prior?.myShare != null) {
                req.prior.myShare
            } else {
                sheetDebit.myShare
            }
            val origRow = if (isAlreadyVoid) {
                sheetDebit.toChainRow(voidTab).copy(
                    amount = owed,
                    status = req.prior?.status ?: "Carried Fwd",
                    text = req.prior?.merchant ?: sheetDebit.description.removePrefix("[Void] ")
                )
            } else {
                sheetDebit.toChainRow(voidTab)
            }
            val resolution = if (kotlin.math.abs(owed - (origTotal - origMyShare)) >= 0.02) {
                com.financeautomation.domain.usecase.CarriedResolution.Touched
            } else {
                com.financeautomation.domain.usecase.CarriedDebtChain.resolve(
                    origRow,
                    laterDebits,
                    owed
                )
            }
            when (resolution) {
                is com.financeautomation.domain.usecase.CarriedResolution.Untouched -> receivableCopies = resolution.copies
                com.financeautomation.domain.usecase.CarriedResolution.Touched -> return VoidDelivery.Blocked(
                    com.financeautomation.domain.model.VoidDecision.BlockReason.DEBT_PARTIALLY_OR_FULLY_REPAID, null, sheetDebit
                )
                com.financeautomation.domain.usecase.CarriedResolution.Unknown -> return VoidDelivery.Blocked(
                    com.financeautomation.domain.model.VoidDecision.BlockReason.DEBT_CARRIED_FORWARD, null, sheetDebit
                )
            }
        } else if (goneAfterCarry) {
            // The row is gone. After a delivery that already succeeded no open copy is left either.
            val text = com.financeautomation.domain.usecase.CarriedCopies.stripPrefixes(
                (req.prior?.merchant ?: txn.merchant).removePrefix("[Void] ")
            )
            val openCopy = allLaterMonths.flatMap { it.debits }.any {
                it.status.equals("Pending", ignoreCase = true) && it.dateSerial == txn.dateSerial &&
                    com.financeautomation.domain.usecase.CarriedCopies.stripPrefixes(it.description)
                        .equals(text, ignoreCase = true)
            }
            if (openCopy) {
                return VoidDelivery.Blocked(
                    com.financeautomation.domain.model.VoidDecision.BlockReason.DEBT_CARRIED_FORWARD, null, sheetDebit
                )
            }
        }

        // A payment recorded after the void was asked for, or on another device, shows only on the sheet
        if (sheetDebit != null && !wasReceivableCarried && !sheetDebit.status.equals("Void", ignoreCase = true) &&
            com.financeautomation.domain.usecase.VoidDecisionEngine.receivableTouched(
                sheetDebit.totalAmount, sheetDebit.myShare, sheetDebit.owedToMe, sheetDebit.companions
            )
        ) {
            return VoidDelivery.Blocked(
                com.financeautomation.domain.model.VoidDecision.BlockReason.RECEIVABLE_PARTLY_SETTLED, null, sheetDebit
            )
        }

        val debtCopies = (decision as? com.financeautomation.domain.model.VoidDecision.VoidBoth)?.carriedCopies.orEmpty()
        val debtsToVoid = mutableListOf<SheetDebt>()
        debtToVoid?.let { debtsToVoid.add(it) }
        for (copy in debtCopies) {
            val targetWb = workbookForTab(copy.tab)
            val isV1 = payableRowIsV1(sheets, targetWb, copy.tab, copy.row, copy.uuid)
            val candidate = com.financeautomation.domain.usecase.PayableCandidate(
                uuid = copy.uuid, paidBy = copy.party, whatFor = copy.text, amountIOwe = copy.amount,
                repaymentStatus = copy.status, dateIncurredSerial = copy.dateSerial, timeSerial = copy.timeSerial,
                tabName = copy.tab, sheetRowIndex = copy.row
            )
            debtsToVoid.add(SheetDebt(candidate, copy.tab, copy.row, isV1))
        }
        val receivableLayouts = mutableListOf<Pair<com.financeautomation.domain.usecase.ChainRow, Boolean>>()
        for (copy in receivableCopies) {
            val targetWb = workbookForTab(copy.tab)
            receivableLayouts.add(copy to debitRowIsV1(sheets, targetWb, copy.tab, copy.row, copy.uuid))
        }
        // The decision did not block, so any debt noted for this expense is voided now, already void or gone
        val localDebtIds = (listOfNotNull(req.linkedPayableId, exact?.candidate?.uuid) +
            debtsToVoid.map { it.candidate.uuid }).filter { it.isNotBlank() }.toSet()
        val copyExpenseIds = receivableCopies.map { it.uuid }.filter { it.isNotBlank() }.toSet()

        val distinctWbs = listOfNotNull(voidSpreadsheetId, nextSpreadsheetId).distinct()

        fun isWorkbookAlreadyVoided(wb: String, wbEdits: List<CellEdit>): Boolean {
            val monthsForWb = if (wb == voidSpreadsheetId) {
                listOfNotNull(month) + laterMonths
            } else {
                nextSnap?.monthTabs.orEmpty()
            }
            return wbEdits.all { edit ->
                val mTab = monthsForWb.find { it.tabName.equals(edit.tab, ignoreCase = true) } ?: return@all false
                val debit = mTab.debits.find { it.rowNumber == edit.row }
                if (debit != null) {
                    debit.status.equals("Void", ignoreCase = true) &&
                        debit.description.startsWith("[Void] ") &&
                        kotlin.math.abs(debit.owedToMe) < 0.01
                } else {
                    val payable = mTab.payables.find { it.rowNumber == edit.row }
                    if (payable != null) {
                        payable.repaymentStatus.equals("Void", ignoreCase = true) &&
                            payable.whatFor.startsWith("[Void] ") &&
                            kotlin.math.abs(payable.amountIOwe) < 0.01
                    } else {
                        false
                    }
                }
            }
        }

        // 4. Writes across target workbooks, judging each workbook separately so retries do not get stuck
        val wrote: Boolean
        if (req.deleteSheetRow) {
            val ranges = mutableListOf<Pair<String, String>>()
            if (targetRow != null) {
                val end = if (debitIsV1) "K" else "L"
                ranges.add(voidSpreadsheetId to "'$voidTab'!A$targetRow:$end$targetRow")
                val idColumn = if (debitIsV1) SheetSchemaConstants.COL_LETTER_DEBIT_UUID_V1 else SheetSchemaConstants.COL_LETTER_DEBIT_UUID
                ranges.add(voidSpreadsheetId to "'$voidTab'!$idColumn$targetRow")
            }
            for (debt in debtsToVoid) {
                val wb = workbookForTab(debt.tab)
                val tab = debt.tab
                val row = debt.row
                val start = if (debt.isV1) "V" else "W"
                val end = if (debt.isV1) "AB" else "AC"
                ranges.add(wb to "'$tab'!$start$row:$end$row")
                val idColumn = if (debt.isV1) SheetSchemaConstants.COL_LETTER_PAYABLE_UUID_V1 else SheetSchemaConstants.COL_LETTER_PAYABLE_UUID
                ranges.add(wb to "'$tab'!$idColumn$row")
            }
            for ((copy, isV1) in receivableLayouts) {
                val wb = workbookForTab(copy.tab)
                val end = if (isV1) "K" else "L"
                ranges.add(wb to "'${copy.tab}'!A${copy.row}:$end${copy.row}")
                val idColumn = if (isV1) SheetSchemaConstants.COL_LETTER_DEBIT_UUID_V1 else SheetSchemaConstants.COL_LETTER_DEBIT_UUID
                ranges.add(wb to "'${copy.tab}'!$idColumn${copy.row}")
            }
            val rangesByWb = ranges.groupBy({ it.first }, { it.second })
            var anyWrote = false
            for (wb in distinctWbs) {
                val wbRanges = rangesByWb[wb].orEmpty()
                if (wbRanges.isNotEmpty()) {
                    sheets.batchClearValues(wb, wbRanges).orFail()
                    anyWrote = true
                }
            }
            wrote = anyWrote
        } else {
            val edits = mutableListOf<Pair<String, CellEdit>>()
            if (targetRow != null) {
                val debit = LedgerDebit(
                    tab = voidTab,
                    row = targetRow,
                    uuid = txn.id,
                    dateSerial = txn.dateSerial,
                    timeSerial = txn.timeSerial,
                    account = txn.account,
                    item = sheetDebit?.description?.takeIf { it.isNotBlank() } ?: txn.merchant,
                    tripTag = txn.tripTag,
                    category = txn.category,
                    total = expenseTotal,
                    companions = txn.companions,
                    myShare = txn.myShare,
                    owed = txn.owedToMe,
                    status = txn.status.value
                )
                voidTransactionUseCase.voidDebit(debit).edits.forEach { edits.add(voidSpreadsheetId to it) }
            }
            for (debt in debtsToVoid) {
                val wb = workbookForTab(debt.tab)
                val whatFor = debt.candidate.whatFor.removePrefix("[Void] ").trim()
                if (debt.isV1) {
                    edits.add(wb to CellEdit(tab = debt.tab, row = debt.row, column = "Y", value = "[Void] $whatFor"))
                    edits.add(wb to CellEdit(tab = debt.tab, row = debt.row, column = "Z", value = 0.0))
                    edits.add(wb to CellEdit(tab = debt.tab, row = debt.row, column = "AB", value = "Void"))
                } else {
                    val payable = LedgerPayable(
                        tab = debt.tab,
                        row = debt.row,
                        uuid = debt.candidate.uuid,
                        dateIncurredSerial = debt.candidate.dateIncurredSerial,
                        timeSerial = debt.candidate.timeSerial,
                        paidBy = debt.candidate.paidBy,
                        whatFor = whatFor,
                        amountOwed = debt.candidate.amountIOwe,
                        dateRepaidSerial = null,
                        status = debt.candidate.repaymentStatus
                    )
                    voidTransactionUseCase.voidPayable(payable).edits.forEach { edits.add(wb to it) }
                }
            }
            for (copy in receivableCopies) {
                val wb = workbookForTab(copy.tab)
                val row = LedgerDebit(
                    tab = copy.tab, row = copy.row, uuid = copy.uuid, dateSerial = copy.dateSerial,
                    timeSerial = copy.timeSerial, account = txn.account, item = copy.text, tripTag = txn.tripTag,
                    category = txn.category, total = copy.amount, companions = copy.party, myShare = 0.0,
                    owed = copy.amount, status = copy.status
                )
                voidTransactionUseCase.voidDebit(row).edits.forEach { edits.add(wb to it) }
            }
            val editsByWb = edits.groupBy({ it.first }, { it.second })
            var anyWrote = false
            for (wb in distinctWbs) {
                val wbEdits = editsByWb[wb].orEmpty()
                if (wbEdits.isEmpty()) continue
                if (isWorkbookAlreadyVoided(wb, wbEdits)) continue
                val updates = wbEdits.associate { "'${it.tab}'!${it.column}${it.row}" to listOf(listOf(it.value)) }
                sheets.batchUpdateValues(wb, updates).orFail()
                anyWrote = true
            }
            wrote = anyWrote
        }
        return VoidDelivery.Done(wrote, localDebtIds, targetRow, copyExpenseIds)
    }

    /** Brings the local entry and its debts in line with a void the sheet accepted, also after a restore. */
    private suspend fun applyDeliveredVoid(
        id: String,
        req: com.financeautomation.domain.model.VoidExpenseRequest,
        done: VoidDelivery.Done
    ) {
        val tDao = resolveTransactionDao()
        val pDao = resolvePayableDao()
        runInDbTransaction {
            done.copyExpenseIds.forEach { copyId ->
                val copy = tDao.getById(copyId)
                if (copy != null) {
                    if (req.deleteSheetRow) {
                        tDao.deleteById(copyId)
                    } else {
                        tDao.voidTransaction(copyId, "[Void] ${copy.merchant.removePrefix("[Void] ")}")
                        tDao.updateSyncState(copyId, SyncState.VOID.name, copy.sheetRowIndex)
                    }
                }
            }
            if (req.deleteSheetRow) {
                tDao.deleteById(id)
                done.debtIds.forEach { pDao?.deleteByUuid(it) }
            } else {
                val current = tDao.getById(id)
                if (current != null) {
                    tDao.voidTransaction(id, "[Void] ${current.merchant.removePrefix("[Void] ")}")
                    tDao.updateSyncState(id, SyncState.VOID.name, done.row ?: current.sheetRowIndex)
                }
                done.debtIds.forEach { debtId ->
                    val debt = pDao?.getByUuid(debtId)
                    if (debt != null) {
                        pDao?.upsert(
                            debt.copy(
                                repaymentStatus = "Void",
                                amountIOwe = 0.0,
                                whatFor = "[Void] ${debt.whatFor.removePrefix("[Void] ")}"
                            )
                        )
                    }
                }
            }
        }
    }

    private suspend fun applySheetDebit(id: String, sheetDebit: com.financeautomation.data.remote.LedgerDebitRow) {
        val tDao = resolveTransactionDao()
        runInDbTransaction {
            val current = tDao.getById(id) ?: return@runInDbTransaction
            tDao.update(
                current.copy(
                    totalAmount = sheetDebit.totalAmount,
                    merchant = sheetDebit.description,
                    category = sheetDebit.category,
                    myShare = sheetDebit.myShare,
                    owedToMe = sheetDebit.owedToMe,
                    status = sheetDebit.status,
                    companions = sheetDebit.companions,
                    sheetRowIndex = sheetDebit.rowNumber,
                    syncState = SyncState.SYNCED.name
                )
            )
        }
    }

    private suspend fun restoreFromSheet(
        id: String,
        req: com.financeautomation.domain.model.VoidExpenseRequest
    ): Result<Unit> {
        val tDao = resolveTransactionDao()
        val current = tDao.getById(id) ?: return Result.Success(Unit)
        val client = googleSheetsClient ?: return Result.Error(IllegalStateException("No GoogleSheetsClient"))
        val baseSpreadsheetId = reconcileSpreadsheetId() ?: preferencesRepository?.getSpreadsheetIdSync()
            ?: return Result.Error(IllegalStateException("No spreadsheet configured"))
        val txnYear = Instant.ofEpochMilli(current.timestamp).atZone(sheetTimeZone).year
        val yearSpreadsheetId = preferencesRepository?.getSpreadsheetIdForYearSync(txnYear)
        val spreadsheetId = if (!yearSpreadsheetId.isNullOrBlank()) yearSpreadsheetId else baseSpreadsheetId

        val expectedTab = formatMonthTabName(current.timestamp)
        var foundSpreadsheetId = spreadsheetId
        var foundTab: String? = null
        var foundRow: Int? = null

        val expectedRowRes = findDebitRow(spreadsheetId, expectedTab, id)
        if (expectedRowRes is Result.Error) {
            return Result.Error(expectedRowRes.exception)
        } else if (expectedRowRes is Result.Success && expectedRowRes.data != null) {
            foundTab = expectedTab
            foundRow = expectedRowRes.data
        } else {
            val tabsRes = client.getSheetTabsWithIds(spreadsheetId)
            if (tabsRes is Result.Error) {
                return Result.Error(tabsRes.exception)
            }
            if (tabsRes is Result.Success) {
                for (tab in tabsRes.data.keys.filter { it != expectedTab && MONTH_TAB_PATTERN.matches(it) }) {
                    val r = findDebitRow(spreadsheetId, tab, id)
                    if (r is Result.Error) {
                        return Result.Error(r.exception)
                    } else if (r is Result.Success && r.data != null) {
                        foundTab = tab
                        foundRow = r.data
                        break
                    }
                }
            }
        }

        if (foundTab == null) {
            val nextYear = txnYear + 1
            val nextId = preferencesRepository?.getSpreadsheetIdForYearSync(nextYear)
            if (!nextId.isNullOrBlank()) {
                val nextTabs = client.getSheetTabsWithIds(nextId)
                if (nextTabs is Result.Error) {
                    return Result.Error(nextTabs.exception)
                }
                if (nextTabs is Result.Success) {
                    for (tab in nextTabs.data.keys.filter { MONTH_TAB_PATTERN.matches(it) }) {
                        val r = findDebitRow(nextId, tab, id)
                        if (r is Result.Error) {
                            return Result.Error(r.exception)
                        } else if (r is Result.Success && r.data != null) {
                            foundSpreadsheetId = nextId
                            foundTab = tab
                            foundRow = r.data
                            break
                        }
                    }
                }
            }
        }

        if (foundTab == null) {
            // Not found on sheet: distinct from "could not read"
            return Result.Success(Unit)
        }

        val snapRes = client.readLedgerSnapshot(foundSpreadsheetId) { it.equals(foundTab, ignoreCase = true) }
        if (snapRes is Result.Error) {
            return Result.Error(snapRes.exception)
        }
        val snapshot = (snapRes as? Result.Success)?.data
        if (snapshot == null || !snapshot.isComplete) {
            return Result.Error(java.io.IOException("Sheet snapshot read was incomplete"))
        }
        val month = snapshot.monthTabs.firstOrNull { it.tabName.equals(foundTab, ignoreCase = true) }
            ?: return Result.Success(Unit)
        val sheetDebit = month.debits.firstOrNull { it.uuid.equals(id, ignoreCase = true) || it.rowNumber == foundRow }
            ?: return Result.Success(Unit)

        applySheetDebit(id, sheetDebit)

        val linkedId = req.linkedPayableId ?: AccountingUtils.linkedPayableIdForExpense(id)
        if (linkedId != null) {
            val sheetDebt = month.payables.firstOrNull { it.uuid.equals(linkedId, ignoreCase = true) }
            val pDao = resolvePayableDao()
            val localDebt = pDao?.getByUuid(linkedId)
            if (sheetDebt != null && localDebt != null) {
                runInDbTransaction {
                    pDao.upsert(
                        localDebt.copy(
                            amountIOwe = sheetDebt.amountIOwe,
                            repaymentStatus = sheetDebt.repaymentStatus,
                            whatFor = sheetDebt.whatFor
                        )
                    )
                }
            }
        }
        return Result.Success(Unit)
    }

    /** Puts the entry and its debt back as they were before a void that will not reach the sheet. */
    private suspend fun restoreBeforeVoid(
        id: String,
        req: com.financeautomation.domain.model.VoidExpenseRequest
    ): Result<Unit> {
        val prior = req.prior
        if (prior != null) {
            val tDao = resolveTransactionDao()
            val pDao = resolvePayableDao()
            runInDbTransaction {
                val current = tDao.getById(id)
                if (current != null) {
                    tDao.update(
                        current.copy(
                            totalAmount = prior.totalAmount,
                            myShare = prior.myShare,
                            owedToMe = prior.owedToMe,
                            status = prior.status,
                            merchant = prior.merchant,
                            syncState = prior.syncState,
                            reviewState = prior.reviewState
                        )
                    )
                }
                val debt = prior.debtId?.let { pDao?.getByUuid(it) }
                if (debt != null) {
                    pDao?.upsert(
                        debt.copy(amountIOwe = prior.debtAmount, repaymentStatus = prior.debtStatus, whatFor = prior.debtWhatFor)
                    )
                }
            }
            return Result.Success(Unit)
        }

        // Older build void has no saved prior state (req.prior == null).
        // Read the values directly from the sheet (never guess), also for months outside current reconcile window.
        return restoreFromSheet(id, req)
    }

    private suspend fun retryPendingVoidRestores() {
        val qDao = resolveSyncQueueDao()
        val allQueued = qDao.getAllQueueFlow().first()
        for (item in allQueued) {
            if (isRestorePending(item)) {
                val req = AccountingRequestJsonAdapter.voidExpenseRequestFromJson(item.payloadJson)
                val res = restoreBeforeVoid(item.transactionId, req)
                if (res is Result.Success) {
                    val updatedReq = req.copy(restorePending = false, hasRestorePendingField = true)
                    qDao.updatePayloadJson(item.id, AccountingRequestJsonAdapter.voidExpenseRequestToJson(updatedReq))
                    if (!req.hasRestorePendingField && item.lastErrorDetail?.startsWith("Could not restore from sheet") == true) {
                        val originalDetail = extractOriginalDetail(item.lastErrorDetail)
                        qDao.setStatusError(item.id, item.status, item.retryCount, item.lastErrorKind, originalDetail)
                    }
                } else if (res is Result.Error) {
                    val restoreMsg = res.exception.message ?: res.exception.javaClass.simpleName
                    Diagnostics.record("VoidRestore", "Failed to retry restore for void: ${com.financeautomation.core.utils.PrivacyScrubber.scrub(restoreMsg)}")
                    val updatedReq = req.copy(restorePending = true, hasRestorePendingField = true)
                    qDao.updatePayloadJson(item.id, AccountingRequestJsonAdapter.voidExpenseRequestToJson(updatedReq))
                }
            }
        }
    }

    /** The sheet refused the void: the local rows go back, the debt takes the sheet's values, the user is told. */
    private suspend fun undoBlockedVoid(
        id: String,
        req: com.financeautomation.domain.model.VoidExpenseRequest,
        blocked: VoidDelivery.Blocked
    ): Result<Unit> {
        val restoreRes = if (req.prior != null) {
            restoreBeforeVoid(id, req)
        } else if (blocked.debit != null) {
            applySheetDebit(id, blocked.debit)
            Result.Success(Unit)
        } else {
            restoreBeforeVoid(id, req)
        }
        if (restoreRes is Result.Error) {
            return restoreRes
        }
        // The values saved with the void can be older than the payment that blocked it; the sheet has the new ones
        if (blocked.reason == com.financeautomation.domain.model.VoidDecision.BlockReason.RECEIVABLE_PARTLY_SETTLED &&
            blocked.debit != null
        ) {
            applySheetDebit(id, blocked.debit)
        }
        val onSheet = blocked.debt?.candidate
        if (onSheet != null) {
            val pDao = resolvePayableDao()
            val local = pDao?.getByUuid(onSheet.uuid)
            if (local != null) {
                pDao?.upsert(
                    local.copy(
                        amountIOwe = onSheet.amountIOwe,
                        repaymentStatus = onSheet.repaymentStatus,
                        whatFor = onSheet.whatFor
                    )
                )
            }
        }
        preferencesRepository?.setPreference(PreferencesRepository.KEY_VOID_BLOCKED_NOTICE, blocked.reason.name, isDirty = false)
        Diagnostics.record("VoidFriendPaid", "Void blocked at sync: reason=${blocked.reason.name}")
        return Result.Success(Unit)
    }

    override suspend fun takeVoidBlockedNotice(): com.financeautomation.domain.model.VoidDecision.BlockReason? =
        withContext(ioDispatcher) {
            val saved = preferencesRepository?.getPreference(PreferencesRepository.KEY_VOID_BLOCKED_NOTICE)
            if (saved.isNullOrBlank()) return@withContext null
            preferencesRepository?.setPreference(PreferencesRepository.KEY_VOID_BLOCKED_NOTICE, null, isDirty = false)
            com.financeautomation.domain.model.VoidDecision.BlockReason.entries.firstOrNull { it.name == saved }
        }

    private var lastVoidIncludedDebtHolder = false

    override fun consumeLastVoidIncludedDebt(): Boolean {
        val included = lastVoidIncludedDebtHolder
        lastVoidIncludedDebtHolder = false
        return included
    }

    private var lastVoidNoticeHolder: String? = null
    private var lastVoidBlockReasonHolder: com.financeautomation.domain.model.VoidDecision.BlockReason? = null
    private var lastVoidBlockedSourceMonthHolder: String? = null

    override fun consumeLastVoidNotice(): String? {
        val n = lastVoidNoticeHolder
        lastVoidNoticeHolder = null
        return n
    }

    override fun consumeLastVoidBlockReason(): com.financeautomation.domain.model.VoidDecision.BlockReason? {
        val r = lastVoidBlockReasonHolder
        lastVoidBlockReasonHolder = null
        return r
    }

    override fun consumeLastVoidBlockedSourceMonth(): String? {
        val m = lastVoidBlockedSourceMonthHolder
        lastVoidBlockedSourceMonthHolder = null
        return m
    }

    /**
     * Asks for a background sync after something was queued. A failure to schedule must never fail the save,
     * because the periodic job still picks the queue up.
     */
    private fun requestSync() {
        try {
            onTriggerSync?.invoke()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            com.financeautomation.core.utils.Diagnostics.record("TransactionRepositoryImpl", "sync request failed: ${e.javaClass.simpleName}")
        }
    }

    private suspend inline fun <T> runInDbTransaction(crossinline block: suspend () -> T): T {
        val db = databaseProvider?.invoke()
        return if (db != null) {
            db.withTransaction { block() }
        } else {
            block()
        }
    }

    override suspend fun requeueYearForNewWorkbook(year: Int) = requeueYearForNewWorkbook(year, null)

    /** The tab of every expense row in [workbookId], by id. Empty when that workbook cannot be read any more. */
    private suspend fun expenseTabsOf(workbookId: String?): Map<String, String> {
        val sheets = googleSheetsClient
        if (workbookId.isNullOrBlank() || sheets == null) return emptyMap()
        val snapshot = sheets.readLedgerSnapshot(workbookId)
        if (snapshot !is Result.Success) {
            Diagnostics.record("WorkbookRecovery", "OLD_WORKBOOK_UNREADABLE")
            return emptyMap()
        }
        return snapshot.data.monthTabs.flatMap { month ->
            month.debits.mapNotNull { row -> row.uuid?.takeIf { it.isNotBlank() }?.let { it to month.tabName } }
        }.toMap()
    }

    /** Counts workbook replacements, so a sync run can tell that the queue it read is out of date. */
    private var workbookRefills = 0

    override suspend fun requeueYearForNewWorkbook(year: Int, previousWorkbookId: String?) = withContext(ioDispatcher) {
        withSyncLock {
            workbookRefills++
            Diagnostics.record("WorkbookRecovery", "WORKBOOK_REPLACED")

            val zone = ZoneId.of("Asia/Kolkata")
            val startMillis = ZonedDateTime.of(year, 1, 1, 0, 0, 0, 0, zone).toInstant().toEpochMilli()
            val endMillis = ZonedDateTime.of(year + 1, 1, 1, 0, 0, 0, 0, zone).toInstant().toEpochMilli()
            val startSerial = DateSerialUtils.toDateSerial(java.time.LocalDate.of(year, 1, 1))
            val endSerial = DateSerialUtils.toDateSerial(java.time.LocalDate.of(year + 1, 1, 1))

            val tDao = resolveTransactionDao()
            val qDao = resolveSyncQueueDao()
            val inDao = resolveInflowDao()
            val pDao = resolvePayableDao()

            // A carried copy keeps its original date, so neither the month nor the year of its date says where it is.
            // The replaced workbook does, when it can still be read; otherwise it is the month after its source
            val previousYearStart = ZonedDateTime.of(year - 1, 1, 1, 0, 0, 0, 0, zone).toInstant().toEpochMilli()
            val dated = tDao.getAllForYear(previousYearStart, endMillis)
            val hasCopies = dated.any { com.financeautomation.domain.usecase.CarriedCopies.homeMonth(it.merchant) != null }
            val oldTabs = if (hasCopies) expenseTabsOf(previousWorkbookId) else emptyMap()
            fun oldTab(txn: TransactionEntity): String? =
                oldTabs[txn.id]?.takeIf { com.financeautomation.domain.usecase.CarriedCopies.homeMonth(txn.merchant) != null }
            fun homeYear(txn: TransactionEntity): Int =
                oldTab(txn)?.takeLast(2)?.toIntOrNull()?.let { 2000 + it }
                    ?: com.financeautomation.domain.usecase.CarriedCopies.homeMonth(txn.merchant)?.year
                    ?: Instant.ofEpochMilli(txn.timestamp).atZone(zone).year
            // A voided row that was on a sheet stays there marked [Void]. One removed from the sheet is gone from
            // the phone too, and one voided before it was ever sent has no row number
            // A void still waiting to be sent has to run against the new sheet, so its entry is copied as it was
            // before the void. One queued by an old build does not say how that was, and is dropped as before
            val waitingVoids = waitingVoids()
            val waitingIds = qDao.getActiveTransactionIds().toSet()
            val voidedOnSheet = tDao.getTransactionsFlow().first().filter {
                it.id !in waitingIds &&
                it.status.equals("Void", ignoreCase = true) && it.sheetRowIndex != null &&
                    it.timestamp >= previousYearStart && it.timestamp < endMillis
            }
            val underWaitingVoid = waitingVoids.keys.mapNotNull { tDao.getById(it) }.filter {
                it.timestamp >= previousYearStart && it.timestamp < endMillis
            }
            val txns = (dated + voidedOnSheet + underWaitingVoid)
                .distinctBy { it.id }
                .filter { homeYear(it) == year }
                .sortedBy { it.timestamp }
            // An expense still waiting for its first delivery has not been split or netted on any sheet yet
            val neverDelivered = qDao.getAllPending()
                .filter {
                    it.operationType == SyncQueueEntity.OP_INSERT && !it.payloadJson.startsWith(RESTORE_ROW_PREFIX)
                }
                .map { it.transactionId }
                .toSet()
            val voidInflows = inDao?.getAllInflows()?.first().orEmpty().filter {
                it.status.equals("VOID", ignoreCase = true) && it.timestamp >= startMillis && it.timestamp < endMillis
            }
            val inflows = (inDao?.getAllForYear(startMillis, endMillis).orEmpty() + voidInflows)
                .distinctBy { it.id }
                .sortedBy { it.timestamp }
            val voidPayables = pDao?.getAll().orEmpty().filter {
                it.repaymentStatus.equals("Void", ignoreCase = true) &&
                    (it.dateIncurredSerial?.let { day -> day >= startSerial && day < endSerial }
                        ?: (it.updatedAt >= startMillis && it.updatedAt < endMillis))
            }
            val payables = (pDao?.getAllForYear(startSerial, endSerial, startMillis, endMillis).orEmpty() + voidPayables)
                .distinctBy { it.uuid }
            val activeIds = qDao.getActiveTransactionIds().toSet()

            val voidYearIds = activeIds.filter { id ->
                val entity = tDao.getById(id)
                entity != null && entity.timestamp >= startMillis && entity.timestamp < endMillis && entity.status.equals("Void", ignoreCase = true)
            }
            val allTxnIdsToDelete = (txns.map { it.id } + voidYearIds).distinct()

            runInDbTransaction {
                if (allTxnIdsToDelete.isNotEmpty()) {
                    allTxnIdsToDelete.chunked(SQLITE_IN_CHUNK).forEach { chunk ->
                        qDao.deletePendingForTransactions(chunk)
                    }
                    // The waiting voids go back; they keep their time, so the copied rows are sent before them
                    waitingVoids.filterKeys { it in allTxnIdsToDelete }.values.forEach { qDao.insert(it.first) }
                }

                // The copied debts already show every waiting repayment of this year. One that also had money left
                // over cannot be split safely, so it is held for the owner instead of being applied twice
                for (waiting in qDao.getAllPending()) {
                    if (waiting.operationType != SyncQueueEntity.OP_LOG_REPAYMENT || waiting.planJson != null) continue
                    val request = AccountingRequestJsonAdapter.repaymentRequestFromJson(waiting.payloadJson)
                    if (Instant.ofEpochMilli(request.timestamp).atZone(zone).year != year) continue
                    val left = request.unapplied
                    if (left != null && left <= com.financeautomation.domain.utils.Tolerances.MONEY_LEFT) {
                        qDao.deleteById(waiting.id)
                    } else {
                        qDao.setStatusError(
                            waiting.id, SyncQueueEntity.STATUS_FAILED, waiting.retryCount, SyncErrorKind.PARTLY_SENT.name,
                            "The new sheet already shows what this repayment paid off. Check the sheet, then discard " +
                                "this item and enter only what is missing."
                        )
                    }
                }

                val currentPending = qDao.getAllPending()

                val pendingCreditIds = currentPending.filter {
                    it.operationType == SyncQueueEntity.OP_LOG_CREDIT
                }.map { it.transactionId }.toSet()
                val inflowsToRestore = inflows.filterNot { it.id in pendingCreditIds }

                val remainingPending = qDao.getAllPending()
                val minPendingCreatedAt = remainingPending.minOfOrNull { it.createdAt }
                val totalRestoreCount = txns.size + inflowsToRestore.size + payables.size
                val baseTimestamp = if (minPendingCreatedAt != null) {
                    minPendingCreatedAt - 1000L - (totalRestoreCount * 10L)
                } else {
                    System.currentTimeMillis()
                }
                var restoreIndex = 0L

                for (txn in txns) {
                    tDao.resetSyncStateForRequeue(txn.id)
                    qDao.insert(
                        SyncQueueEntity(
                            transactionId = txn.id,
                            operationType = SyncQueueEntity.OP_INSERT,
                            payloadJson = if (txn.id in neverDelivered) {
                                txn.id
                            } else {
                                RESTORE_ROW_PREFIX + txn.id + (oldTab(txn)?.let { "$RESTORE_TAB_MARK$it" } ?: "")
                            },
                            status = SyncQueueEntity.STATUS_PENDING,
                            createdAt = baseTimestamp + (restoreIndex++) * 10L
                        )
                    )
                }
                for (inflow in inflowsToRestore) {
                    qDao.insert(
                        SyncQueueEntity(
                            transactionId = inflow.id,
                            operationType = SyncQueueEntity.OP_RESTORE_INFLOW,
                            payloadJson = AccountingRequestJsonAdapter.restoreInflowRequestToJson(
                                com.financeautomation.domain.model.RestoreInflowRequest(inflow.id, inflow.timestamp)
                            ),
                            status = SyncQueueEntity.STATUS_PENDING,
                            createdAt = baseTimestamp + (restoreIndex++) * 10L
                        )
                    )
                }
                for (payable in payables) {
                    qDao.insert(
                        SyncQueueEntity(
                            transactionId = payable.uuid,
                            operationType = SyncQueueEntity.OP_RESTORE_PAYABLE,
                            payloadJson = AccountingRequestJsonAdapter.restorePayableRequestToJson(
                                com.financeautomation.domain.model.RestorePayableRequest(payable.uuid, payable.tabName, year)
                            ),
                            status = SyncQueueEntity.STATUS_PENDING,
                            createdAt = baseTimestamp + (restoreIndex++) * 10L
                        )
                    )
                }
            }
        }
        requestSync()
    }

    private suspend fun resolveTransactionDao(): TransactionDao =
        transactionDao ?: transactionDaoProvider?.invoke()
            ?: throw IllegalStateException("TransactionDao or provider must be supplied")

    private suspend fun resolveSyncQueueDao(): SyncQueueDao =
        syncQueueDao ?: syncQueueDaoProvider?.invoke()
            ?: throw IllegalStateException("SyncQueueDao or provider must be supplied")

    private suspend fun resolvePayableDao(): PayableDao? =
        payableDao ?: payableDaoProvider?.invoke()

    private suspend fun resolveLineageDao(): LineageDao? =
        lineageDao ?: lineageDaoProvider?.invoke() ?: databaseProvider?.invoke()?.lineageDao()

    private suspend fun resolveInflowDao(): InflowDao? =
        inflowDao ?: inflowDaoProvider?.invoke() ?: databaseProvider?.invoke()?.inflowDao()

    override fun getTransactions(): Flow<List<Transaction>> = flow {
        val dao = resolveTransactionDao()
        emitAll(dao.getTransactionsFlow().map { list -> list.map { it.toDomain() } })
    }.flowOn(ioDispatcher)

    override fun getNeedsReview(): Flow<List<Transaction>> = flow {
        val dao = resolveTransactionDao()
        emitAll(dao.getNeedsReviewFlow().map { list -> list.map { it.toDomain() } })
    }.flowOn(ioDispatcher)

    override suspend fun getTransactionById(id: String): Transaction? = withContext(ioDispatcher) {
        resolveTransactionDao().getById(id)?.toDomain()
    }

    override suspend fun insertTransaction(transaction: Transaction): Result<Unit> =
        insertTransactionWith(transaction) {}

    override suspend fun insertTransactionWith(
        transaction: Transaction,
        inSameTransaction: suspend () -> Unit
    ): Result<Unit> = withContext(ioDispatcher) {
        try {
            if (isFuture(transaction.timestamp, nowMillis = clock())) return@withContext Result.Error(TimeGuardConstants.FUTURE_DATE_MESSAGE)
            val tDao = resolveTransactionDao()
            val qDao = resolveSyncQueueDao()
            val entity = TransactionEntity.fromDomain(transaction)
            runInDbTransaction {
                tDao.insert(entity)
                inSameTransaction()

                if (transaction.syncState == SyncState.PENDING) {
                    val queueItem = SyncQueueEntity(
                        transactionId = transaction.id,
                        operationType = SyncQueueEntity.OP_INSERT,
                        payloadJson = transaction.id
                    )
                    qDao.insert(queueItem)
                }
            }
            if (transaction.syncState == SyncState.PENDING) requestSync()
            Result.Success(Unit)
        } catch (e: Exception) {
            Result.Error(e)
        }
    }

    override suspend fun updateTransaction(transaction: Transaction): Result<Unit> = withContext(ioDispatcher) {
        // Wait for a running sync: it may be delivering this very row, and the edit must be queued after it
        withSyncLock {
        try {
            if (isFuture(transaction.timestamp, nowMillis = clock())) return@withSyncLock Result.Error(TimeGuardConstants.FUTURE_DATE_MESSAGE)
            val tDao = resolveTransactionDao()
            val qDao = resolveSyncQueueDao()
            val existing = tDao.getById(transaction.id)
            val entity = TransactionEntity.fromDomain(transaction)
            if (existing != null && existing.status.equals(TransactionStatus.CARRIED_FWD.value, ignoreCase = true)) {
                val changed = ExpenseUpdateMerge.changedColumns(ExpenseRow.of(existing.toDomain()), ExpenseRow.of(transaction))
                if (changed.any { it in ExpenseUpdateMerge.MONEY_COLUMNS || it in ExpenseUpdateMerge.MATCHING_COLUMNS }) {
                    return@withSyncLock Result.Error(EditBlockedException(EditBlockReason.DEBT_CARRIED))
                }
            }
            runInDbTransaction {
                tDao.update(entity)
                queueExpenseUpdate(qDao, transaction.id, existing, entity)
            }
            requestSync()
            Result.Success(Unit)
        } catch (e: Exception) {
            Result.Error(e)
        }
        }
    }

    override suspend fun logCredit(
        settler: String,
        amount: Double,
        explicitRefs: List<String>,
        account: String,
        inflowType: String,
        reason: String,
        timestamp: Long
    ): Result<String> = withContext(ioDispatcher) {
        try {
            if (!amount.isFinite() || amount <= 0.0) return@withContext Result.Error(IllegalArgumentException(AMOUNT_MESSAGE))
            if (isFuture(timestamp, nowMillis = clock())) return@withContext Result.Error(TimeGuardConstants.FUTURE_DATE_MESSAGE)
            val reqId = "cred_${UUID.randomUUID().toString().replace("-", "").take(12)}"
            val req = LogCreditRequest(
                requestId = reqId,
                settler = settler,
                amount = amount,
                explicitRefs = explicitRefs,
                account = account,
                inflowType = inflowType,
                reason = reason,
                timestamp = timestamp
            )
            val queueItem = SyncQueueEntity(
                transactionId = reqId,
                operationType = SyncQueueEntity.OP_LOG_CREDIT,
                payloadJson = AccountingRequestJsonAdapter.creditRequestToJson(req)
            )
            val inflow = InflowEntity(
                id = reqId,
                timestamp = timestamp,
                amount = amount,
                account = account,
                inflowType = inflowType,
                source = settler,
                note = reason,
                createdAt = System.currentTimeMillis(),
                status = "CONFIRMED"
            )
            runInDbTransaction {
                resolveInflowDao()?.insert(inflow)
                resolveSyncQueueDao().insert(queueItem)
            }
            requestSync()
            Result.Success(reqId)
        } catch (e: Exception) {
            Result.Error(e)
        }
    }

    override suspend fun logPayable(
        creditor: String,
        amount: Double,
        whatFor: String,
        timestamp: Long,
        category: String
    ): Result<String> = withContext(ioDispatcher) {
        try {
            if (!amount.isFinite() || amount <= 0.0) return@withContext Result.Error(IllegalArgumentException(AMOUNT_MESSAGE))
            if (isFuture(timestamp, nowMillis = clock())) return@withContext Result.Error(TimeGuardConstants.FUTURE_DATE_MESSAGE)
            val suffix = UUID.randomUUID().toString().replace("-", "").take(12)
            val reqId = "pay_$suffix"
            val txnId = "txn_$suffix"
            val effectiveCategory = category.trim().ifBlank { com.financeautomation.core.constants.CategoryConstants.CATEGORY_OTHER }
            val dateSerial = DateSerialUtils.toDateSerial(timestamp)
            val timeSerial = DateSerialUtils.toTimeSerial(timestamp)
            val desc = whatFor.trim().ifBlank { "Paid by $creditor" }

            val txnEntity = TransactionEntity(
                id = txnId,
                timestamp = timestamp,
                dateSerial = dateSerial,
                timeSerial = timeSerial,
                account = "Other",
                merchant = desc,
                tripTag = "",
                category = effectiveCategory,
                totalAmount = amount,
                companions = "Personal",
                myShare = amount,
                owedToMe = 0.0,
                status = TransactionStatus.PERSONAL.value,
                sourcePackage = "",
                reviewState = ReviewState.CONFIRMED.name,
                syncState = SyncState.PENDING.name,
                sheetRowIndex = null
            )
            resolveTransactionDao().insert(txnEntity)

            val pDao = resolvePayableDao()
            val effectiveWhatFor = com.financeautomation.core.utils.PayableFormatUtils.buildEffectiveWhatFor(whatFor, effectiveCategory)
            pDao?.upsert(
                PayableEntity(
                    uuid = reqId,
                    dateIncurredSerial = dateSerial,
                    timeSerial = timeSerial,
                    paidBy = creditor,
                    whatFor = effectiveWhatFor,
                    amountIOwe = amount,
                    dateRepaidSerial = null,
                    repaymentStatus = "Pending",
                    tabName = "",
                    sheetRowIndex = null
                )
            )

            val req = LogPayableRequest(
                requestId = reqId,
                creditor = creditor,
                amount = amount,
                whatFor = whatFor,
                timestamp = timestamp,
                category = effectiveCategory,
                transactionId = txnId
            )
            val queueItem = SyncQueueEntity(
                transactionId = reqId,
                operationType = SyncQueueEntity.OP_LOG_PAYABLE,
                payloadJson = AccountingRequestJsonAdapter.payableRequestToJson(req)
            )
            resolveSyncQueueDao().insert(queueItem)
            requestSync()
            Result.Success(reqId)
        } catch (e: Exception) {
            Result.Error(e)
        }
    }

    override suspend fun logFriendPaid(
        creditor: String,
        amount: Double,
        whatFor: String,
        timestamp: Long,
        category: String
    ): Result<String> = logPayable(creditor, amount, whatFor, timestamp, category)

    override suspend fun logRepayment(
        creditor: String,
        amount: Double,
        explicitRef: String?,
        timestamp: Long
    ): Result<String> = logRepayment(creditor, amount, explicitRef, timestamp, null, null)

    override suspend fun logRepayment(
        creditor: String,
        amount: Double,
        explicitRef: String?,
        timestamp: Long,
        account: String?,
        note: String?
    ): Result<String> = withContext(ioDispatcher) {
        try {
            if (!amount.isFinite() || amount <= 0.0) return@withContext Result.Error(IllegalArgumentException(AMOUNT_MESSAGE))
            if (isFuture(timestamp, nowMillis = clock())) return@withContext Result.Error(TimeGuardConstants.FUTURE_DATE_MESSAGE)

            val pDao = resolvePayableDao()
            val allPayables = pDao?.getAll().orEmpty()
            val openPayables = allPayables.filter {
                (it.repaymentStatus.equals("Pending", ignoreCase = true) || it.repaymentStatus.equals("Partial", ignoreCase = true)) &&
                    com.financeautomation.domain.utils.AccountingUtils.tokens(it.paidBy).any { token ->
                        com.financeautomation.domain.utils.AccountingUtils.eq(token, creditor)
                    } &&
                    it.amountIOwe > 0.0
            }

            if (openPayables.isEmpty()) {
                return@withContext Result.Error(
                    IllegalStateException("Nothing is owed to $creditor")
                )
            }

            fun PayableEntity.toLedger() = com.financeautomation.domain.model.LedgerPayable(
                tab = tabName,
                row = sheetRowIndex ?: 0,
                uuid = uuid,
                dateIncurredSerial = dateIncurredSerial,
                timeSerial = timeSerial,
                paidBy = paidBy,
                whatFor = whatFor,
                amountOwed = amountIOwe,
                dateRepaidSerial = dateRepaidSerial,
                status = repaymentStatus
            )
            // The debt the user picked comes first, then the order the sheet repays in
            val sortedOpenPayables = openPayables
                .sortedWith(Comparator { a, b ->
                    com.financeautomation.domain.usecase.RepaymentOrder.payables.compare(a.toLedger(), b.toLedger())
                })
                .sortedBy { if (!explicitRef.isNullOrBlank() && it.uuid.equals(explicitRef.trim(), ignoreCase = true)) 0 else 1 }

            var remainingRepayment = amount
            val dateSerial = DateSerialUtils.toDateSerial(timestamp)
            for (openPayable in sortedOpenPayables) {
                if (remainingRepayment <= com.financeautomation.domain.utils.Tolerances.MONEY_LEFT) break
                val repRes = nettingUseCase.applyRepaymentToPayable(
                    openPayable.toLedger(),
                    creditor,
                    remainingRepayment,
                    dateSerial
                ) ?: continue

                remainingRepayment = com.financeautomation.domain.utils.AccountingUtils.round2(remainingRepayment - repRes.applied)
                val updatedPayable = openPayable.copy(
                    amountIOwe = repRes.newOwed,
                    repaymentStatus = repRes.newStatus,
                    paidBy = repRes.newPaidBy,
                    dateRepaidSerial = dateSerial
                )
                pDao?.upsert(updatedPayable)
            }

            val reqId = "rep_${UUID.randomUUID().toString().replace("-", "").take(12)}"
            val req = LogRepaymentRequest(
                requestId = reqId,
                creditor = creditor,
                amount = amount,
                explicitRef = explicitRef,
                timestamp = timestamp,
                account = account,
                note = note,
                unapplied = remainingRepayment
            )
            val queueItem = SyncQueueEntity(
                transactionId = reqId,
                operationType = SyncQueueEntity.OP_LOG_REPAYMENT,
                payloadJson = AccountingRequestJsonAdapter.repaymentRequestToJson(req)
            )
            resolveSyncQueueDao().insert(queueItem)
            requestSync()
            Result.Success(reqId)
        } catch (e: Exception) {
            Result.Error(e)
        }
    }

    override suspend fun carryForward(
        targetTab: String,
        sourceTab: String?
    ): Result<Unit> = withContext(ioDispatcher) {
        try {
            val qDao = resolveSyncQueueDao()
            val allQ = qDao.getAllQueueFlow().first()
            val alreadyWaiting = allQ
                .filter { it.operationType == SyncQueueEntity.OP_CARRY_FORWARD && it.status != SyncQueueEntity.STATUS_FAILED }
                .map { AccountingRequestJsonAdapter.carryForwardRequestFromJson(it.payloadJson) }
                .any { it.targetTab == targetTab && it.sourceTab == sourceTab }
            if (alreadyWaiting) {
                return@withContext Result.Success(Unit)
            }

            // A failed carry for the same tabs was not delivered; clear it so the fresh attempt is queued
            val existingFailed = allQ
                .filter { it.operationType == SyncQueueEntity.OP_CARRY_FORWARD && it.status == SyncQueueEntity.STATUS_FAILED }
                .filter {
                    runCatching {
                        AccountingRequestJsonAdapter.carryForwardRequestFromJson(it.payloadJson)
                    }.getOrNull()?.let { req -> req.targetTab == targetTab && req.sourceTab == sourceTab } == true
                }
            existingFailed.forEach { qDao.deleteById(it.id) }

            val reqId = "cf_${UUID.randomUUID().toString().replace("-", "").take(12)}"
            val accs = accountRepository?.getAllAccounts(includeArchived = false)?.map { it.name } ?: emptyList()
            val cats = categoryRepository?.getAllCategories(includeArchived = false)?.map { it.name } ?: emptyList()
            val req = CarryForwardRequest(
                targetTab = targetTab,
                sourceTab = sourceTab,
                accounts = accs,
                categories = cats
            )
            val queueItem = SyncQueueEntity(
                transactionId = reqId,
                operationType = SyncQueueEntity.OP_CARRY_FORWARD,
                payloadJson = AccountingRequestJsonAdapter.carryForwardRequestToJson(req)
            )
            resolveSyncQueueDao().insert(queueItem)
            requestSync()
            Result.Success(Unit)
        } catch (e: Exception) {
            Result.Error(e)
        }
    }

    /**
     * One run per month is enough once it reached the sheet; the first three days run again to catch rows added late.
     * When the year turned and January's carry never ran, it is queued first so the debts of the previous year's
     * workbook are not left behind.
     */
    override suspend fun planMonthlyCarry(now: java.time.ZonedDateTime): List<Pair<String, String>> = withContext(ioDispatcher) {
        // Before sign in there is no ledger to carry anything in
        if (preferencesRepository != null && preferencesRepository.getGoogleAccountEmailSync().isNullOrBlank()) {
            return@withContext emptyList()
        }
        val current = java.time.YearMonth.from(now)
        val done = preferencesRepository?.getPreference(PreferencesRepository.KEY_CARRY_DONE_MONTH)
            ?.let { saved -> runCatching { java.time.YearMonth.parse(saved) }.getOrNull() }
        if (done != null && done >= current && now.dayOfMonth > 3) return@withContext emptyList()

        val ownStep = carryStep(current)
        if (current.monthValue == 1) {
            // January's own carry reads the previous year's workbook; without one there is nothing to carry
            return@withContext if (hasWorkbookForYear(current.year - 1)) listOf(ownStep) else emptyList()
        }
        val yearOpened = preferencesRepository?.getPreference(PreferencesRepository.KEY_CARRY_YEAR_OPENED)?.toIntOrNull()
        if (yearOpened != current.year && hasWorkbookForYear(current.year - 1)) {
            listOf(carryStep(java.time.YearMonth.of(current.year, 1)), ownStep)
        } else {
            listOf(ownStep)
        }
    }

    private fun carryStep(target: java.time.YearMonth): Pair<String, String> {
        val formatter = DateTimeFormatter.ofPattern("MMMyy", Locale.US)
        return target.atDay(1).format(formatter) to target.minusMonths(1).atDay(1).format(formatter)
    }

    /** True when a workbook of [year] is known or found, and also when the search itself failed (the carry retries). */
    private suspend fun hasWorkbookForYear(year: Int): Boolean {
        if (!preferencesRepository?.getSpreadsheetIdForYearSync(year).isNullOrBlank()) return true
        return when (val found = workbookResolver?.findExisting(year)) {
            is Result.Success -> !found.data.isNullOrBlank()
            is Result.Error -> true
            else -> false
        }
    }

    /**
     * Records a carry that reached the sheet. A carry into this month covers every earlier month. A carry into a past
     * month leaves the open rows there, so that month is added to [deliveredMonths] and a catch-up follows.
     */
    private suspend fun noteCarryDelivered(item: SyncQueueEntity, deliveredMonths: MutableSet<java.time.YearMonth>) {
        val req = AccountingRequestJsonAdapter.carryForwardRequestFromJson(item.payloadJson)
        val key = com.financeautomation.data.remote.AccountingSyncExecutor.parseMonthKey(req.targetTab) ?: return
        val target = java.time.YearMonth.of(key / 12, key % 12 + 1)
        val current = java.time.YearMonth.from(Instant.ofEpochMilli(clock()).atZone(sheetTimeZone))
        if (target > current) return // the executor moves nothing into a month that has not started
        if (target.monthValue == 1) {
            preferencesRepository?.setPreference(PreferencesRepository.KEY_CARRY_YEAR_OPENED, target.year.toString(), isDirty = false)
        }
        if (target == current) {
            preferencesRepository?.setPreference(PreferencesRepository.KEY_CARRY_DONE_MONTH, current.toString(), isDirty = false)
            deliveredMonths.removeAll { it.year == current.year || current.monthValue == 1 }
        } else {
            deliveredMonths.add(target)
        }
    }

    override suspend fun closeYear(year: Int): Result<Unit> = withContext(ioDispatcher) {
        try {
            val reqId = "yc_${UUID.randomUUID().toString().replace("-", "").take(12)}"
            val req = YearCloseRequest(year = year)
            val queueItem = SyncQueueEntity(
                transactionId = reqId,
                operationType = SyncQueueEntity.OP_YEAR_CLOSE,
                payloadJson = AccountingRequestJsonAdapter.yearCloseRequestToJson(req)
            )
            resolveSyncQueueDao().insert(queueItem)
            requestSync()
            Result.Success(Unit)
        } catch (e: Exception) {
            Result.Error(e)
        }
    }

    override suspend fun voidTransaction(id: String): Result<Unit> = voidTransaction(id, false)

    override suspend fun voidTransaction(id: String, deleteSheetRow: Boolean): Result<Unit> = withContext(ioDispatcher) {
        // A running sync may be delivering this very row; wait for it so the decision below sees the final queue
        withSyncLock { voidTransactionLocked(id, deleteSheetRow) }
    }

    private suspend fun voidTransactionLocked(id: String, deleteSheetRow: Boolean = false): Result<Unit> {
        try {
            val tDao = resolveTransactionDao()
            val qDao = resolveSyncQueueDao()
            val existing = tDao.getById(id)
            if (existing == null) {
                val iDao = resolveInflowDao()
                val existingInflow = iDao?.getById(id)
                if (existingInflow != null) {
                    return voidInflowLocked(id, iDao, deleteSheetRow)
                }
                return Result.Error(IllegalArgumentException("Transaction not found: $id"))
            }

            val domainTxn = existing.toDomain()
            checkCarriedCopyRefusal(domainTxn)?.let { return Result.Error(it) }

            val voidTitle = if (existing.merchant.startsWith("[Void] ")) {
                existing.merchant
            } else {
                "[Void] ${existing.merchant}"
            }

            lastVoidIncludedDebtHolder = false
            val allQueued = qDao.getAllQueueFlow().first()
            val previousVoids = allQueued.filter { it.operationType == SyncQueueEntity.OP_VOID && it.transactionId == id }
            val waitingVoid = previousVoids.firstOrNull { it.status != SyncQueueEntity.STATUS_FAILED }
            if (waitingVoid != null && existing.status.equals(TransactionStatus.VOID.value, ignoreCase = true)) {
                // Already on its way, and decided then. Only a newly ticked delete box changes it.
                val waiting = AccountingRequestJsonAdapter.voidExpenseRequestFromJson(waitingVoid.payloadJson)
                if (deleteSheetRow && !waiting.deleteSheetRow) {
                    qDao.deleteById(waitingVoid.id)
                    qDao.insert(
                        SyncQueueEntity(
                            transactionId = id,
                            operationType = SyncQueueEntity.OP_VOID,
                            payloadJson = AccountingRequestJsonAdapter.voidExpenseRequestToJson(waiting.copy(deleteSheetRow = true))
                        )
                    )
                }
                requestSync()
                return Result.Success(Unit)
            }

            val linkedPayId = AccountingUtils.linkedPayableIdForExpense(id)
            val queuedPayable = queuedPayableFor(id, allQueued)
            val pDao = resolvePayableDao()
            val allPayables = pDao?.getAll() ?: emptyList()
            val exactLinked = (allPayables.firstOrNull { it.uuid == linkedPayId }
                ?: allPayables.firstOrNull { it.uuid == queuedPayable?.transactionId })?.toCandidate()

            val decision = com.financeautomation.domain.usecase.VoidDecisionEngine.decide(
                expenseTotal = existing.totalAmount,
                expenseId = existing.id,
                merchant = existing.merchant,
                account = existing.account,
                dateSerial = existing.dateSerial,
                timeSerial = existing.timeSerial,
                exactLinkedPayable = exactLinked,
                allPayableCandidates = allPayables.map { it.toCandidate() },
                category = existing.category,
                queuedPayableId = queuedPayable?.transactionId,
                queuedDeliveryNets = queuedPayable != null && deliveryNetsDebt(queuedPayable, existing.totalAmount),
                carried = { candidate -> localCarriedDebt(candidate, allPayables, existing.totalAmount) }
            )

            val receivableCarried = isCarriedStatus(existing.status)
            if (receivableCarried && decision !is com.financeautomation.domain.model.VoidDecision.Block &&
                carriedReceivableSeenTouched(existing)
            ) {
                val reason = com.financeautomation.domain.model.VoidDecision.BlockReason.DEBT_PARTIALLY_OR_FULLY_REPAID
                lastVoidBlockReasonHolder = reason
                com.financeautomation.core.utils.Diagnostics.record("VoidFriendPaid", "Void blocked: reason=${reason.name}")
                return Result.Error(com.financeautomation.domain.model.VoidBlockedException(reason))
            }

            if (decision is com.financeautomation.domain.model.VoidDecision.Block) {
                lastVoidBlockReasonHolder = decision.reason
                com.financeautomation.core.utils.Diagnostics.record(
                    "VoidFriendPaid",
                    "Void blocked: reason=${decision.reason.name}"
                )
                return Result.Error(com.financeautomation.domain.model.VoidBlockedException(decision.reason))
            }
            lastVoidIncludedDebtHolder =
                decision is com.financeautomation.domain.model.VoidDecision.VoidBoth || receivableCarried

            val hasPendingStandardInsert = existing.sheetRowIndex == null &&
                allQueued.any {
                    it.transactionId == id && it.operationType == SyncQueueEntity.OP_INSERT && it.planJson == null &&
                        !isCopyForNewWorkbook(it)
                }
            val hasPendingFriendPaidInsert = existing.sheetRowIndex == null &&
                queuedPayable != null && queuedPayable.planJson == null

            val neverDelivered = hasPendingStandardInsert || hasPendingFriendPaidInsert
            if (neverDelivered) {
                runInDbTransaction {
                    qDao.deleteByTransactionId(id)
                    if (queuedPayable != null) {
                        qDao.deleteByTransactionId(queuedPayable.transactionId)
                        val targetPayId = if (decision is com.financeautomation.domain.model.VoidDecision.VoidBoth) decision.payableId else queuedPayable.transactionId
                        val linkedDebt = pDao?.getAll()?.firstOrNull { it.uuid == targetPayId || it.uuid == linkedPayId }
                        if (linkedDebt != null) {
                            if (deleteSheetRow) {
                                pDao?.deleteByUuid(linkedDebt.uuid)
                            } else {
                                val voidWhat = if (linkedDebt.whatFor.startsWith("[Void] ")) linkedDebt.whatFor else "[Void] ${linkedDebt.whatFor}"
                                pDao?.upsert(linkedDebt.copy(repaymentStatus = "Void", amountIOwe = 0.0, whatFor = voidWhat))
                            }
                        }
                    }
                    if (deleteSheetRow) {
                        tDao.deleteById(id)
                    } else {
                        tDao.voidTransaction(id, voidTitle)
                    }
                }
                requestSync()
                return Result.Success(Unit)
            }

            if (!receivableCarried && !existing.status.equals(TransactionStatus.VOID.value, ignoreCase = true) &&
                com.financeautomation.domain.usecase.VoidDecisionEngine.receivableTouched(
                    existing.totalAmount, existing.myShare, existing.owedToMe, existing.companions
                )
            ) {
                val reason = com.financeautomation.domain.model.VoidDecision.BlockReason.RECEIVABLE_PARTLY_SETTLED
                lastVoidBlockReasonHolder = reason
                com.financeautomation.core.utils.Diagnostics.record("VoidFriendPaid", "Void blocked: reason=${reason.name}")
                return Result.Error(com.financeautomation.domain.model.VoidBlockedException(reason))
            }

            var linkedUntouchedPayId: String? = null
            val debtBefore = (decision as? com.financeautomation.domain.model.VoidDecision.VoidBoth)
                ?.let { pDao?.getByUuid(it.payableId) }
            val prior = com.financeautomation.domain.model.VoidPriorState(
                totalAmount = existing.totalAmount,
                myShare = existing.myShare,
                owedToMe = existing.owedToMe,
                status = existing.status,
                merchant = existing.merchant,
                syncState = existing.syncState,
                reviewState = existing.reviewState,
                debtId = debtBefore?.uuid,
                debtAmount = debtBefore?.amountIOwe ?: 0.0,
                debtStatus = debtBefore?.repaymentStatus.orEmpty(),
                debtWhatFor = debtBefore?.whatFor.orEmpty()
            )
            runInDbTransaction {
                // A void that failed earlier is replaced by this one
                previousVoids.forEach { qDao.deleteById(it.id) }
                if (decision is com.financeautomation.domain.model.VoidDecision.VoidBoth) {
                    val debt = pDao?.getByUuid(decision.payableId)
                    linkedUntouchedPayId = decision.payableId
                    if (debt != null) {
                        val voidWhat = if (debt.whatFor.startsWith("[Void] ")) debt.whatFor else "[Void] ${debt.whatFor}"
                        pDao?.upsert(debt.copy(repaymentStatus = "Void", amountIOwe = 0.0, whatFor = voidWhat))
                    }
                }

                tDao.voidTransaction(id, voidTitle)

                // If queuedPayable has planJson, DO NOT drop it: leave it so it completes its writes, and OP_VOID voids it cleanly
                if (queuedPayable != null && queuedPayable.planJson == null) {
                    qDao.deleteByTransactionId(queuedPayable.transactionId)
                }

                val req = com.financeautomation.domain.model.VoidExpenseRequest(
                    id = id,
                    deleteSheetRow = deleteSheetRow,
                    linkedPayableId = linkedUntouchedPayId,
                    prior = prior
                )
                val queueItem = SyncQueueEntity(
                    transactionId = id,
                    operationType = SyncQueueEntity.OP_VOID,
                    payloadJson = AccountingRequestJsonAdapter.voidExpenseRequestToJson(req)
                )
                qDao.insert(queueItem)
            }
            requestSync()
            return Result.Success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return Result.Error(e)
        }
    }

    /**
     * Voids an income entry. Caller holds the sync lock.
     * - Credit still in the queue: it never reached the sheet, so it is simply dropped.
     * - Credit already delivered: a void is queued so the sheet row is corrected too.
     */
    private suspend fun voidInflowLocked(id: String, iDao: InflowDao, deleteSheetRow: Boolean = false): Result<Unit> {
        val qDao = resolveSyncQueueDao()
        val inflow = iDao.getById(id) ?: return Result.Error(IllegalArgumentException("Transaction not found: $id"))
        val queued = qDao.getAllQueueFlow().first().filter { it.transactionId == id }
        if (queued.any { it.operationType == SyncQueueEntity.OP_LOG_CREDIT }) {
            runInDbTransaction {
                qDao.deleteByTransactionId(id)
                if (deleteSheetRow) {
                    iDao.deleteById(id)
                } else {
                    iDao.updateStatus(id, "VOID")
                }
            }
            return Result.Success(Unit)
        }
        if (queued.any { it.operationType == SyncQueueEntity.OP_VOID_INFLOW }) {
            if (deleteSheetRow) {
                iDao.deleteById(id)
            } else {
                iDao.updateStatus(id, "VOID")
            }
            return Result.Success(Unit)
        }
        if (preferencesRepository?.getPreference(SettledInflowMarker.key(id)) == "1") {
            return Result.Error(IllegalStateException(SettledInflowMarker.BLOCKED_MESSAGE))
        }
        val request = com.financeautomation.domain.model.VoidInflowRequest(
            inflowId = id,
            timestamp = inflow.timestamp,
            deleteSheetRow = deleteSheetRow
        )
        runInDbTransaction {
            iDao.updateStatus(id, "VOID")
            qDao.insert(
                SyncQueueEntity(
                    transactionId = id,
                    operationType = SyncQueueEntity.OP_VOID_INFLOW,
                    payloadJson = AccountingRequestJsonAdapter.voidInflowRequestToJson(request)
                )
            )
        }
        requestSync()
        return Result.Success(Unit)
    }

    override suspend fun undoRecentSave(id: String): Result<Unit> = withContext(ioDispatcher) {
        withSyncLock {
            try {
                val tDao = resolveTransactionDao()
                val qDao = resolveSyncQueueDao()
                val existing = tDao.getById(id)
                if (existing == null) {
                    val iDao = resolveInflowDao()
                    if (iDao?.getById(id) != null) {
                        return@withSyncLock voidInflowLocked(id, iDao)
                    }
                    // Payables and repayments have no local row: they exist only as a queue item until delivered
                    val queued = qDao.getAllQueueFlow().first().filter { it.transactionId == id }
                    val isLoggedEntry = id.startsWith("pay_") || id.startsWith("rep_")
                    if (isLoggedEntry && queued.isNotEmpty()) {
                        if (id.startsWith("pay_")) {
                            val qItem = queued.first()
                            if (qItem.planJson != null) {
                                val expenseId = AccountingRequestJsonAdapter.payableRequestFromJson(qItem.payloadJson).transactionId
                                    ?: return@withSyncLock Result.Error(IllegalStateException("The linked expense is unknown"))
                                return@withSyncLock voidTransactionLocked(expenseId)
                            }
                            try {
                                val payReq = AccountingRequestJsonAdapter.payableRequestFromJson(qItem.payloadJson)
                                payReq.transactionId?.let { tid ->
                                    tDao.voidTransaction(tid, "[Void] Friend paid")
                                }
                                resolvePayableDao()?.deleteByUuid(id)
                            } catch (_: Exception) {}
                        }
                        qDao.deleteByTransactionId(id)
                        return@withSyncLock Result.Success(Unit)
                    }
                    if (isLoggedEntry) {
                        return@withSyncLock Result.Error(
                            IllegalStateException("This entry is already recorded on the sheet, so it can no longer be undone here")
                        )
                    }
                    return@withSyncLock Result.Error(IllegalArgumentException("Transaction not found: $id"))
                }

                val allQueued = qDao.getAllQueueFlow().first()
                val linkedPayId = AccountingUtils.linkedPayableIdForExpense(id)
                val queuedPayable = allQueued.firstOrNull {
                    it.operationType == SyncQueueEntity.OP_LOG_PAYABLE && (
                        it.transactionId == linkedPayId ||
                        (it.payloadJson != null && it.payloadJson.contains(id))
                    )
                }
                val pendingInsert = qDao.getAllPending().any {
                    it.transactionId == id && it.operationType == SyncQueueEntity.OP_INSERT && it.planJson == null
                }
                val pendingFriendPaid = queuedPayable != null && queuedPayable.planJson == null

                if ((pendingInsert || pendingFriendPaid) && existing.sheetRowIndex == null) {
                    val voidTitle = if (existing.merchant.startsWith("[Void] ")) {
                        existing.merchant
                    } else {
                        "[Void] ${existing.merchant}"
                    }
                    runInDbTransaction {
                        qDao.deleteByTransactionId(id)
                        if (queuedPayable != null) {
                            qDao.deleteByTransactionId(queuedPayable.transactionId)
                            resolvePayableDao()?.deleteByUuid(queuedPayable.transactionId)
                            if (linkedPayId != null) {
                                resolvePayableDao()?.deleteByUuid(linkedPayId)
                            }
                        }
                        tDao.voidTransaction(id, voidTitle)
                    }
                    Result.Success(Unit)
                } else {
                    voidTransactionLocked(id)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.Error(e)
            }
        }
    }

    private class VoidedScan(val transactionIds: List<String>, val inflowIds: List<String>, val skipped: Int)

    /** Voided rows split into those safe to delete and those whose void is still queued for the sheet. */
    private suspend fun scanVoided(): VoidedScan {
        val queue = resolveSyncQueueDao().getAllQueueFlow().first()
        // Any queue item, pending or failed, means the sheet may still show the row as live: keep it
        val waiting = queue.map { it.transactionId }.toSet()
        val voidedTxns = resolveTransactionDao().getTransactionsFlow().first()
            .filter { it.status.equals(TransactionStatus.VOID.value, ignoreCase = true) }
        val voidedInflows = resolveInflowDao()?.getAllInflows()?.first().orEmpty()
            .filter { it.status.equals("VOID", ignoreCase = true) }
        return VoidedScan(
            transactionIds = voidedTxns.map { it.id }.filter { it !in waiting },
            inflowIds = voidedInflows.map { it.id }.filter { it !in waiting },
            skipped = voidedTxns.count { it.id in waiting } + voidedInflows.count { it.id in waiting }
        )
    }

    override suspend fun previewVoidedHistory(): com.financeautomation.domain.model.VoidedHistory = withContext(ioDispatcher) {
        val scan = scanVoided()
        com.financeautomation.domain.model.VoidedHistory(scan.transactionIds.size, scan.inflowIds.size, scan.skipped)
    }

    override suspend fun clearVoidedHistory(): Result<com.financeautomation.domain.model.VoidedHistory> = withContext(ioDispatcher) {
        withSyncLock {
            try {
                val scan = scanVoided()
                val tDao = resolveTransactionDao()
                val qDao = resolveSyncQueueDao()
                val iDao = resolveInflowDao()
                runInDbTransaction {
                    // Conditional: a row whose void was undone in the meantime is no longer void and is kept
                    scan.transactionIds.forEach { id ->
                        if (tDao.deleteIfVoid(id)) qDao.deleteByTransactionId(id)
                    }
                    scan.inflowIds.forEach { id ->
                        if (iDao?.deleteIfVoid(id) == true) qDao.deleteByTransactionId(id)
                    }
                }
                Result.Success(com.financeautomation.domain.model.VoidedHistory(scan.transactionIds.size, scan.inflowIds.size, scan.skipped))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.Error(e)
            }
        }
    }

    override suspend fun discardQueueItem(queueItemId: Long): Result<Unit> = withContext(ioDispatcher) {
        withSyncLock {
            try {
                val qDao = resolveSyncQueueDao()
                val item = qDao.getById(queueItemId) ?: return@withSyncLock Result.Success(Unit)
                val copies = qDao.getAllQueueFlow().first()
                    .filter { it.transactionId == item.transactionId && it.operationType == item.operationType }
                runInDbTransaction {
                    copies.forEach { qDao.deleteById(it.id) }
                    qDao.deleteById(queueItemId)
                }
                // Requests such as a credit have no local transaction row; only rows that exist need their state set
                if (resolveTransactionDao().getById(item.transactionId) != null || resolveInflowDao()?.getById(item.transactionId) != null) {
                    // Giving up on a copy of an old row does not make the expense untrue
                    discardLocalOnly(
                        item.transactionId,
                        voidIt = item.operationType == SyncQueueEntity.OP_INSERT && !isCopyForNewWorkbook(item)
                    )
                }
                if (item.operationType == SyncQueueEntity.OP_LOG_PAYABLE) discardUndeliveredFriendPaid(item)
                Result.Success(Unit)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.Error(e)
            }
        }
    }

    /**
     * A discarded friend paid entry would leave its expense waiting forever, counted but never sent, and its debt open.
     * Both are taken out here, like a discarded expense. A row that did reach the sheet comes back with the next read.
     */
    private suspend fun discardUndeliveredFriendPaid(item: SyncQueueEntity) {
        val expenseId = AccountingRequestJsonAdapter.payableRequestFromJson(item.payloadJson).transactionId ?: return
        val expense = resolveTransactionDao().getById(expenseId) ?: return
        if (expense.sheetRowIndex != null) return
        discardLocalOnly(expenseId, voidIt = true)
        resolvePayableDao()?.deleteByUuid(item.transactionId)
    }

    override suspend fun discardLocalOnly(id: String, voidIt: Boolean): Result<Unit> = withContext(ioDispatcher) {
        try {
            val tDao = resolveTransactionDao()
            val existing = tDao.getById(id)
            if (existing == null) {
                val iDao = resolveInflowDao()
                val existingInflow = iDao?.getById(id)
                if (existingInflow != null) {
                    val qDao = resolveSyncQueueDao()
                    runInDbTransaction {
                        if (voidIt) {
                            iDao.updateStatus(id, "VOID")
                        }
                        qDao.deleteByTransactionId(id)
                    }
                    return@withContext Result.Success(Unit)
                }
                return@withContext Result.Error(IllegalArgumentException("Transaction not found: $id"))
            }

            val domainTxn = existing.toDomain()
            if (voidIt) {
                checkCarriedCopyRefusal(domainTxn)?.let { return@withContext Result.Error(it) }
            }
            val updated = if (voidIt) {
                val voidTitle = if (existing.merchant.startsWith("[Void] ")) {
                    existing.merchant
                } else {
                    "[Void] ${existing.merchant}"
                }
                existing.copy(
                    status = TransactionStatus.VOID.value,
                    merchant = voidTitle,
                    reviewState = ReviewState.CONFIRMED.name,
                    syncState = SyncState.VOID.name
                )
            } else {
                existing.copy(
                    reviewState = ReviewState.CONFIRMED.name,
                    syncState = if (existing.status.equals(TransactionStatus.VOID.value, ignoreCase = true)) SyncState.VOID.name else SyncState.SYNCED.name
                )
            }
            tDao.update(updated)
            Result.Success(Unit)
        } catch (e: Exception) {
            Result.Error(e)
        }
    }

    override suspend fun findRecentSimilar(
        amount: Double,
        windowMillis: Long
    ): List<Transaction> = withContext(ioDispatcher) {
        val now = System.currentTimeMillis()
        val minTime = now - windowMillis
        val maxTime = now + 5000L
        val epsilon = 0.01
        val minAmount = amount - epsilon
        val maxAmount = amount + epsilon
        resolveTransactionDao().getRecentSimilar(minTime, maxTime, minAmount, maxAmount).map { it.toDomain() }
    }

    private val sheetTimeZone: ZoneId = ZoneId.of("Asia/Kolkata")

    private fun isTransportOrServerError(throwable: Throwable): Boolean = when (throwable) {
        is java.net.SocketTimeoutException,
        is java.net.UnknownHostException,
        is java.net.ConnectException,
        is java.net.NoRouteToHostException -> true
        is com.financeautomation.data.remote.GoogleSheetsApiException -> throwable.isRetryable()
        is GoogleDriveApiException -> throwable.isRetryable()
        is java.io.IOException -> {
            throwable !is com.financeautomation.data.remote.SheetNotFoundException &&
            throwable !is com.financeautomation.data.remote.MalformedResponseException &&
            throwable !is com.financeautomation.data.remote.AuthExpiredException &&
            throwable !is com.financeautomation.data.remote.ResponseTooLargeException
        }
        else -> false
    }

    /** Google asking for a pause: a 429, or a 403 whose reason says a quota or rate limit was hit. */
    private fun isRateLimit(throwable: Throwable?): Boolean =
        throwable is com.financeautomation.data.remote.GoogleSheetsApiException &&
            (throwable.statusCode == 429 || (throwable.statusCode == 403 && throwable.isRetryable()))

    private fun isServerFault(throwable: Throwable): Boolean = when (throwable) {
        is com.financeautomation.data.remote.GoogleSheetsApiException -> throwable.statusCode in 500..599
        is GoogleDriveApiException -> throwable.statusCode in 500..599
        else -> false
    }

    private fun isTransientNetworkFailure(throwable: Throwable?): Boolean = when (throwable) {
        is java.net.SocketTimeoutException,
        is java.net.UnknownHostException,
        is java.net.ConnectException,
        is java.net.NoRouteToHostException,
        is java.net.SocketException -> true
        else -> {
            val msg = throwable?.message?.lowercase().orEmpty()
            msg.contains("unknownhost") ||
            msg.contains("unable to resolve host") ||
            msg.contains("failed to connect") ||
            msg.contains("network unreachable") ||
            msg.contains("connection refused") ||
            msg.contains("socket closed")
        }
    }

    override suspend fun updateAccountName(oldName: String, newName: String): Result<Int> = withContext(ioDispatcher) {
        try {
            val dao = resolveTransactionDao()
            val matching = dao.getByAccount(oldName)
            val count = dao.updateAccountName(oldName, newName)
            val syncedTxns = matching.filter { it.sheetRowIndex != null && it.sheetRowIndex >= 4 }
            if (syncedTxns.isNotEmpty()) {
                val qDao = resolveSyncQueueDao()
                for (txn in syncedTxns) {
                    val after = dao.getById(txn.id) ?: continue
                    queueExpenseUpdate(qDao, txn.id, txn, after)
                }
                requestSync()
            }
            Result.Success(count)
        } catch (e: Exception) {
            Result.Error(e)
        }
    }

    override suspend fun updateCategoryName(oldName: String, newName: String): Result<Int> = withContext(ioDispatcher) {
        try {
            val dao = resolveTransactionDao()
            val matching = dao.getByCategory(oldName)
            val count = dao.updateCategoryName(oldName, newName)
            val syncedTxns = matching.filter { it.sheetRowIndex != null && it.sheetRowIndex >= 4 }
            if (syncedTxns.isNotEmpty()) {
                val qDao = resolveSyncQueueDao()
                for (txn in syncedTxns) {
                    val after = dao.getById(txn.id) ?: continue
                    queueExpenseUpdate(qDao, txn.id, txn, after)
                }
                requestSync()
            }
            Result.Success(count)
        } catch (e: Exception) {
            Result.Error(e)
        }
    }

    override suspend fun updateCompanionName(oldName: String, newName: String): Result<Int> = withContext(ioDispatcher) {
        try {
            val count = resolveTransactionDao().updateCompanionName(oldName, newName)
            Result.Success(count)
        } catch (e: Exception) {
            Result.Error(e)
        }
    }

    private suspend fun markTransportFailure(item: SyncQueueEntity, txn: Transaction, throwable: Throwable? = null) {
        // The transaction keeps its review state: a retryable failure is not a reason to ask the user again
        handleItemTransportFailure(item, throwable)
    }

    /** Called after every sync attempt, successful or not, for example to refresh the home screen widget. */
    var onSyncCompleted: (() -> Unit)? = null

    override suspend fun syncPendingTransactions(): Result<Int> = syncPendingTransactions(userInitiated = false)

    override suspend fun syncPendingTransactions(userInitiated: Boolean): Result<Int> {
        try {
            return runSyncPendingTransactions(userInitiated)
        } finally {
            try {
                onSyncCompleted?.invoke()
            } catch (_: Exception) {
                // A widget refresh must never turn a sync result into a failure
            }
        }
    }

    private suspend fun runSyncPendingTransactions(userInitiated: Boolean): Result<Int> = withContext(ioDispatcher) {
        withSyncLock {
            try {
                if (googleSheetsClient == null || preferencesRepository == null) {
                    return@withSyncLock Result.Success(0)
                }
                // Signed out on purpose: nothing to sync with, and nothing is marked failed. Items wait for the next sign in.
                if (preferencesRepository.getGoogleAccountEmailSync().isNullOrBlank()) {
                    return@withSyncLock Result.Success(0)
                }
                // Google asked the app to wait: make no request at all until the cooldown is over
                if (readGate.isCoolingDown()) {
                    return@withSyncLock Result.Error(
                        com.financeautomation.data.remote.GoogleSheetsApiException(
                            429, "Google asked the app to wait ${readGate.cooldownRemainingMillis() / 1000} seconds; sync will retry"
                        )
                    )
                }

            val transactionDao = resolveTransactionDao()
            val syncQueueDao = resolveSyncQueueDao()

            syncQueueDao.recoverRetryableFailedItems()
            retryPendingVoidRestores()

            val pendingItems = syncQueueDao.getPendingQueueFifo(maxRetries = MAX_SYNC_RETRIES)
            if (pendingItems.isEmpty()) {
                val recRes = reconcileIfDue(userInitiated, queueHadWork = false)
                return@withSyncLock when (recRes) {
                    is Result.Error -> Result.Error(recRes.exception)
                    else -> Result.Success(0)
                }
            }

            val accounts = accountRepository?.getAllAccounts(includeArchived = false)?.map { it.name } ?: emptyList()
            val categories = categoryRepository?.getAllCategories(includeArchived = false)?.map { it.name } ?: emptyList()
            val knownTabsBySpreadsheet = mutableMapOf<String, MutableSet<String>>()

            var syncedCount = 0
            val st = RunState()
            val deliveredMonths = mutableSetOf<java.time.YearMonth>()
            val failedIds = st.failedIds

            val refillsAtStart = workbookRefills
            val (restored, stopAfterRestore) = deliverRestoreRows(pendingItems, st, deliveredMonths)
            syncedCount += restored.size
            val replacedAlready = workbookRefills != refillsAtStart
            if (replacedAlready) requestSync()
            val remaining = if (stopAfterRestore || replacedAlready) emptyList() else pendingItems.filterNot { it.id in restored }

            for (item in remaining) {
                // Items that touch a transaction whose earlier item just failed wait for the next run to keep their order
                if (item.transactionId in failedIds) continue
                try {
                    if (waitsForUnfinishedPlan(item)) continue
                    if (item.operationType == SyncQueueEntity.OP_CONFIG_PUSH) {
                        val configRes = syncConfigUseCase?.push() ?: Result.Success(Unit)
                        val targetSheetId = reconcileSpreadsheetId() ?: preferencesRepository?.getSpreadsheetIdSync()
                        var mirrorSubsErr: Throwable? = null
                        var mirrorTripsErr: Throwable? = null
                        if (!targetSheetId.isNullOrBlank()) {
                            try {
                                val subRes = resolveSubscriptionsSheetSyncCoordinator()?.mirrorToSheet(targetSheetId)
                                if (subRes is Result.Error) {
                                    mirrorSubsErr = subRes.exception
                                }
                            } catch (e: Exception) {
                                if (e is CancellationException) throw e
                                Diagnostics.record("TransactionRepository", "mirrorSubscriptions: ${e.javaClass.simpleName}")
                                mirrorSubsErr = e
                            }
                            try {
                                val tripRes = resolveTripsSheetSyncCoordinator()?.mirrorToSheet(targetSheetId)
                                if (tripRes is Result.Error) {
                                    mirrorTripsErr = tripRes.exception
                                }
                            } catch (e: Exception) {
                                if (e is CancellationException) throw e
                                Diagnostics.record("TransactionRepository", "mirrorTrips: ${e.javaClass.simpleName}")
                                mirrorTripsErr = e
                            }
                        }
                        val effectiveRes = if (configRes is Result.Error) {
                            configRes
                        } else if (mirrorSubsErr != null) {
                            Result.Error(mirrorSubsErr as? Exception ?: Exception(mirrorSubsErr))
                        } else if (mirrorTripsErr != null) {
                            Result.Error(mirrorTripsErr as? Exception ?: Exception(mirrorTripsErr))
                        } else {
                            Result.Success(Unit)
                        }
                        if (effectiveRes is Result.Success) {
                            syncQueueDao.deleteById(item.id)
                            syncedCount++
                        } else if (effectiveRes is Result.Error) {
                            val err = effectiveRes.exception
                            if (isTransportOrServerError(err)) {
                                val isTransient = isTransientNetworkFailure(err) || isRateLimit(err)
                                val newRetries = if (isTransient) item.retryCount else item.retryCount + 1
                                if (newRetries >= MAX_SYNC_RETRIES) {
                                    syncQueueDao.setStatusAndRetryCount(item.id, SyncQueueEntity.STATUS_FAILED, newRetries)
                                } else {
                                    syncQueueDao.setStatusAndRetryCount(item.id, SyncQueueEntity.STATUS_PENDING, newRetries)
                                }
                                st.transportFailure = true
                                // Nothing waits on this update. A server fault on its tabs lets later entries go
                                // on; no network or a rate limit stops the run, as they would fail too
                                if (isServerFault(err)) continue else break
                            } else {
                                syncQueueDao.setStatusAndRetryCount(item.id, SyncQueueEntity.STATUS_FAILED, MAX_SYNC_RETRIES)
                            }
                        }
                        continue
                    }

                if (item.operationType == SyncQueueEntity.OP_LOG_CREDIT ||
                    item.operationType == SyncQueueEntity.OP_VOID_INFLOW ||
                    item.operationType == SyncQueueEntity.OP_LOG_PAYABLE ||
                    item.operationType == SyncQueueEntity.OP_LOG_REPAYMENT ||
                    item.operationType == SyncQueueEntity.OP_CARRY_FORWARD ||
                    item.operationType == SyncQueueEntity.OP_YEAR_CLOSE ||
                    item.operationType == SyncQueueEntity.OP_RESTORE_INFLOW ||
                    item.operationType == SyncQueueEntity.OP_RESTORE_PAYABLE
                ) {
                    val currentYear = java.time.ZonedDateTime.now(sheetTimeZone).year
                    val opYear = when (item.operationType) {
                        SyncQueueEntity.OP_YEAR_CLOSE -> {
                            AccountingRequestJsonAdapter.yearCloseRequestFromJson(item.payloadJson).year
                        }
                        SyncQueueEntity.OP_LOG_CREDIT -> {
                            val req = AccountingRequestJsonAdapter.creditRequestFromJson(item.payloadJson)
                            Instant.ofEpochMilli(req.timestamp).atZone(sheetTimeZone).year
                        }
                        SyncQueueEntity.OP_VOID_INFLOW -> {
                            val req = AccountingRequestJsonAdapter.voidInflowRequestFromJson(item.payloadJson)
                            Instant.ofEpochMilli(req.timestamp).atZone(sheetTimeZone).year
                        }
                        SyncQueueEntity.OP_LOG_PAYABLE -> {
                            val req = AccountingRequestJsonAdapter.payableRequestFromJson(item.payloadJson)
                            Instant.ofEpochMilli(req.timestamp).atZone(sheetTimeZone).year
                        }
                        SyncQueueEntity.OP_LOG_REPAYMENT -> {
                            val req = AccountingRequestJsonAdapter.repaymentRequestFromJson(item.payloadJson)
                            Instant.ofEpochMilli(req.timestamp).atZone(sheetTimeZone).year
                        }
                        SyncQueueEntity.OP_RESTORE_INFLOW -> {
                            val req = AccountingRequestJsonAdapter.restoreInflowRequestFromJson(item.payloadJson)
                            Instant.ofEpochMilli(req.timestamp).atZone(sheetTimeZone).year
                        }
                        SyncQueueEntity.OP_RESTORE_PAYABLE -> {
                            AccountingRequestJsonAdapter.restorePayableRequestFromJson(item.payloadJson).year
                        }
                        SyncQueueEntity.OP_CARRY_FORWARD -> {
                            val req = AccountingRequestJsonAdapter.carryForwardRequestFromJson(item.payloadJson)
                            req.targetTab.takeLast(2).toIntOrNull()?.let { 2000 + it } ?: currentYear
                        }
                        else -> currentYear
                    }

                    val spreadsheetId = if (workbookResolver != null) {
                        when (val resolveResult = workbookResolver.resolveForYear(opYear)) {
                            is Result.Success -> resolveResult.data
                            is Result.Error -> {
                                val err = resolveResult.exception
                                if (failItem(item, null, err, st)) break else continue
                            }
                            is Result.Loading -> {
                                st.transportFailure = true
                                break
                            }
                        }
                    } else {
                        preferencesRepository.getSpreadsheetIdForYearSync(opYear)
                    }
                    if (workbookRefills != refillsAtStart) {
                        requestSync()
                        break
                    }

                    if (spreadsheetId.isNullOrBlank()) {
                        handleItemTransportFailure(item)
                        st.transportFailure = true
                        break
                    }

                    val opTabName = when (item.operationType) {
                        SyncQueueEntity.OP_LOG_CREDIT -> {
                            val req = AccountingRequestJsonAdapter.creditRequestFromJson(item.payloadJson)
                            formatMonthTabName(req.timestamp)
                        }
                        SyncQueueEntity.OP_VOID_INFLOW -> {
                            val req = AccountingRequestJsonAdapter.voidInflowRequestFromJson(item.payloadJson)
                            formatMonthTabName(req.timestamp)
                        }
                        SyncQueueEntity.OP_LOG_PAYABLE -> {
                            val req = AccountingRequestJsonAdapter.payableRequestFromJson(item.payloadJson)
                            formatMonthTabName(req.timestamp)
                        }
                        SyncQueueEntity.OP_LOG_REPAYMENT -> {
                            val req = AccountingRequestJsonAdapter.repaymentRequestFromJson(item.payloadJson)
                            formatMonthTabName(req.timestamp)
                        }
                        SyncQueueEntity.OP_CARRY_FORWARD -> {
                            AccountingRequestJsonAdapter.carryForwardRequestFromJson(item.payloadJson).targetTab
                        }
                        SyncQueueEntity.OP_RESTORE_INFLOW -> {
                            val req = AccountingRequestJsonAdapter.restoreInflowRequestFromJson(item.payloadJson)
                            formatMonthTabName(req.timestamp)
                        }
                        SyncQueueEntity.OP_RESTORE_PAYABLE -> {
                            AccountingRequestJsonAdapter.restorePayableRequestFromJson(item.payloadJson).tabName
                        }
                        else -> "Dashboard"
                    }

                    if (item.operationType != SyncQueueEntity.OP_YEAR_CLOSE && item.operationType != SyncQueueEntity.OP_CARRY_FORWARD) {
                        var knownTabs = knownTabsBySpreadsheet[spreadsheetId]
                        if (knownTabs == null) {
                            val tabsResult = googleSheetsClient.getSheetTabsWithIds(spreadsheetId)
                            if (tabsResult is Result.Success) {
                                val tabsSet = tabsResult.data.keys.toMutableSet()
                                knownTabsBySpreadsheet[spreadsheetId] = tabsSet
                                knownTabs = tabsSet
                            }
                        }
                        if (knownTabs != null && !knownTabs.contains(opTabName)) {
                            val ensureRes = googleSheetsClient.ensureMonthTabExists(spreadsheetId, opTabName, accounts, categories)
                            if (ensureRes is Result.Success) {
                                knownTabs.add(opTabName)
                            } else if (ensureRes is Result.Error) {
                                val err = ensureRes.exception
                                handleItemTransportFailure(item, err)
                                st.transportFailure = true
                                if (isRunWideFailure(err)) break else continue
                            }
                        }
                    }

                    val executor = accountingSyncExecutor
                    var payableOutcome: com.financeautomation.data.remote.PayableOutcome? = null
                    val opResult = when (item.operationType) {
                        SyncQueueEntity.OP_LOG_CREDIT -> executor.executeLogCredit(item, spreadsheetId, opTabName)
                        SyncQueueEntity.OP_VOID_INFLOW -> executor.executeVoidInflow(item, spreadsheetId, opTabName)
                        SyncQueueEntity.OP_LOG_PAYABLE -> {
                            when (val pRes = executor.executeLogPayable(item, spreadsheetId, opTabName)) {
                                is Result.Success -> {
                                    payableOutcome = pRes.data
                                    Result.Success(Unit)
                                }
                                is Result.Error -> Result.Error(pRes.exception)
                                is Result.Loading -> Result.Loading
                            }
                        }
                        SyncQueueEntity.OP_LOG_REPAYMENT -> executor.executeLogRepayment(item, spreadsheetId, opTabName)
                        SyncQueueEntity.OP_CARRY_FORWARD -> executor.executeCarryForward(item, spreadsheetId)
                        SyncQueueEntity.OP_YEAR_CLOSE -> executor.executeYearClose(item, spreadsheetId)
                        SyncQueueEntity.OP_RESTORE_INFLOW -> executor.executeRestoreInflow(
                            item, spreadsheetId, opTabName, hasSettledDebts(item.transactionId)
                        )
                        SyncQueueEntity.OP_RESTORE_PAYABLE -> executor.executeRestorePayable(
                            item, spreadsheetId, opTabName, debtBeforeWaitingVoid(item.transactionId)
                        )
                        else -> Result.Success(Unit)
                    }

                    if (opResult is Result.Success) {
                        if (item.operationType == SyncQueueEntity.OP_LOG_CREDIT) {
                            rememberIfCreditSettledDebts(item.id, item.transactionId)
                        }
                        if (item.operationType == SyncQueueEntity.OP_LOG_REPAYMENT) {
                            // Money left over after a repayment is a new open row in the payment's month. When that
                            // month is over, the catch-up carry has to bring it forward.
                            val sent = syncQueueDao.getById(item.id)?.planJson
                                ?.let { com.financeautomation.data.remote.AccountingPlanJsonAdapter.fromJson(it) }
                            if (!sent?.appends.isNullOrEmpty()) {
                                val paidAt = AccountingRequestJsonAdapter.repaymentRequestFromJson(item.payloadJson).timestamp
                                deliveredMonths.add(java.time.YearMonth.from(Instant.ofEpochMilli(paidAt).atZone(sheetTimeZone)))
                            }
                        }
                        if (item.operationType == SyncQueueEntity.OP_LOG_PAYABLE) {
                            val payReq = AccountingRequestJsonAdapter.payableRequestFromJson(item.payloadJson)
                            val ts = payReq.timestamp
                            deliveredMonths.add(java.time.YearMonth.from(Instant.ofEpochMilli(ts).atZone(sheetTimeZone)))
                            payReq.transactionId?.let { tid ->
                                transactionDao.updateSyncState(tid, SyncState.SYNCED.name)
                            }
                            // A debt already carried on (found by a late retry) keeps what the carry gave it
                            val carriedSince = resolvePayableDao()?.getByUuid(payReq.requestId)?.repaymentStatus
                                .equals("Carried Fwd", ignoreCase = true)
                            payableOutcome?.takeUnless { carriedSince }?.let { outcome ->
                                resolvePayableDao()?.updateAfterNetting(
                                    uuid = payReq.requestId,
                                    amountIOwe = outcome.netAmount,
                                    status = if (outcome.fullyRepaid) "Repaid" else "Pending",
                                    dateRepaidSerial = if (outcome.fullyRepaid) outcome.dateSerial else null
                                )
                            }
                            // The sheet now holds the debt in this month, so later reads can keep it in step
                            resolvePayableDao()?.let { dao ->
                                dao.getByUuid(payReq.requestId)?.let { dao.upsert(it.copy(tabName = opTabName)) }
                            }
                        }
                        if (item.operationType == SyncQueueEntity.OP_CARRY_FORWARD) {
                            noteCarryDelivered(item, deliveredMonths)
                        }
                        syncQueueDao.deleteById(item.id)
                        syncedCount++
                    } else if (opResult is Result.Error) {
                        val err = opResult.exception
                        if (failItem(item, null, err, st)) break else continue
                    }
                    continue
                }

                val txnEntity = transactionDao.getById(item.transactionId)
                if (txnEntity == null) {
                    syncQueueDao.delete(item)
                    continue
                }

                val txn = txnEntity.toDomain()

                // A void must not run while the expense and debt it voids are still being delivered: it would find
                // them missing or half written, and the delivery would then bring them back
                val queuedPayable = queuedPayableFor(item.transactionId, syncQueueDao.getAllQueueFlow().first())
                if (item.operationType == SyncQueueEntity.OP_VOID && queuedPayable != null) {
                    if (queuedPayable.status == SyncQueueEntity.STATUS_FAILED) {
                        val detail = "Waiting behind an earlier failed entry that was only partly sent. Discard or retry that entry first."
                        syncQueueDao.setStatusError(item.id, SyncQueueEntity.STATUS_FAILED, item.retryCount, SyncErrorKind.WAITING_ON_FAILED.name, detail)
                    }
                    continue
                }

                // Skip unconfirmed transactions awaiting user review
                if (txn.reviewState == ReviewState.NEEDS_REVIEW && item.operationType != SyncQueueEntity.OP_VOID) {
                    continue
                }

                val isRestoredRow = item.operationType == SyncQueueEntity.OP_INSERT &&
                    item.payloadJson.startsWith(RESTORE_ROW_PREFIX)
                val restoredHome = if (isRestoredRow) {
                    parseMonthTab(item.payloadJson.substringAfterLast(RESTORE_TAB_MARK, ""))
                        ?: com.financeautomation.domain.usecase.CarriedCopies.homeMonth(txn.merchant)
                } else {
                    null
                }
                val year = restoredHome?.year ?: Instant.ofEpochMilli(txn.timestamp).atZone(sheetTimeZone).year
                var carriedCopyHome: Pair<String, String>? = null
                if (item.operationType != SyncQueueEntity.OP_INSERT) {
                    val located = locateCarriedCopy(txn)
                    if (located is Result.Error) {
                        if (failItem(item, txn, located.exception, st)) break else continue
                    }
                    carriedCopyHome = (located as? Result.Success)?.data
                }
                val spreadsheetId = if (carriedCopyHome != null) {
                    carriedCopyHome.first
                } else if (workbookResolver != null) {
                    when (val resolveResult = workbookResolver.resolveForYear(year)) {
                        is Result.Success -> resolveResult.data
                        is Result.Error -> {
                            val err = resolveResult.exception
                            if (failItem(item, txn, err, st)) break else continue
                        }
                        is Result.Loading -> {
                            st.transportFailure = true
                            break
                        }
                    }
                } else {
                    preferencesRepository.getSpreadsheetIdForYearSync(year)
                }
                if (workbookRefills != refillsAtStart) {
                    requestSync()
                    break
                }

                if (spreadsheetId.isNullOrBlank()) {
                    markTransportFailure(item, txn)
                    st.transportFailure = true
                    break
                }

                val tabName = carriedCopyHome?.second
                    ?: restoredHome?.format(DateTimeFormatter.ofPattern("MMMyy", Locale.US))
                    ?: formatMonthTabName(txn.timestamp)

                // Cache tab list once per spreadsheet per sync run
                var knownTabs = knownTabsBySpreadsheet[spreadsheetId]
                if (knownTabs == null) {
                    when (val tabsResult = googleSheetsClient.getSheetTabsWithIds(spreadsheetId)) {
                        is Result.Success -> {
                            val tabsSet = tabsResult.data.keys.toMutableSet()
                            knownTabsBySpreadsheet[spreadsheetId] = tabsSet
                            knownTabs = tabsSet
                        }
                        is Result.Error -> {
                            val err = tabsResult.exception
                            if (failItem(item, txn, err, st)) break else continue
                        }
                        is Result.Loading -> {
                            st.transportFailure = true
                            break
                        }
                    }
                }

                if (!knownTabs.contains(tabName)) {
                    val tabCheckResult = googleSheetsClient.ensureMonthTabExists(spreadsheetId, tabName, accounts, categories)
                    if (tabCheckResult is Result.Error) {
                        val err = tabCheckResult.exception
                        if (failItem(item, txn, err, st)) break else continue
                    }
                    val wasCreated = (tabCheckResult as Result.Success).data
                    if (wasCreated) {
                        val reqId = "cf_${UUID.randomUUID().toString().replace("-", "").take(12)}"
                        val cfReq = CarryForwardRequest(
                            targetTab = tabName,
                            sourceTab = null,
                            accounts = accounts,
                            categories = categories
                        )
                        val cfQueueItem = SyncQueueEntity(
                            transactionId = reqId,
                            operationType = SyncQueueEntity.OP_CARRY_FORWARD,
                            payloadJson = AccountingRequestJsonAdapter.carryForwardRequestToJson(cfReq)
                        )
                        val cfRowId = syncQueueDao.insert(cfQueueItem)
                        // The queued carry stays for later while an earlier entry is only partly sent
                        val cfRes = if (waitsForUnfinishedPlan(cfQueueItem.copy(id = cfRowId))) null
                        else accountingSyncExecutor.executeCarryForward(cfQueueItem, spreadsheetId)
                        if (cfRes is Result.Success) {
                            noteCarryDelivered(cfQueueItem, deliveredMonths)
                            syncQueueDao.deleteById(cfRowId)
                        }
                    }
                    knownTabs.add(tabName)
                }

                when (item.operationType) {
                    SyncQueueEntity.OP_INSERT -> {
                        val plan: AccountingPlan
                        if (item.planJson != null) {
                            plan = AccountingPlanJsonAdapter.fromJson(item.planJson)
                        } else {
                            // Check if row with this UUID already exists in debit UUID column (AD, or legacy AC on retry)
                            val uuidCheck = findDebitRow(spreadsheetId, tabName, txn.id, checkV1Fallback = (item.retryCount > 0))
                            if (uuidCheck is Result.Success && uuidCheck.data != null) {
                                val existingRow = uuidCheck.data
                                transactionDao.updateSyncState(txn.id, deliveredState(txnEntity), existingRow)
                                syncQueueDao.delete(item)
                                syncedCount++
                                continue
                            } else if (uuidCheck is Result.Error) {
                                val err = uuidCheck.exception
                                if (failItem(item, txn, err, st)) break else continue
                            }

                            // Check for orphan row (same date, time, amount with blank UUID from interrupted prior run)
                            // A first attempt cannot have left a half written row behind, so skip the two reads it costs
                            val orphanCheck: Result<Int?> = if (item.retryCount == 0) Result.Success(null) else googleSheetsClient.findOrphanDebitRow(
                                spreadsheetId, tabName, txn.dateSerial, txn.timeSerial, txn.totalAmount,
                                account = txn.account, description = txn.merchant
                            )
                            if (orphanCheck is Result.Success && orphanCheck.data != null) {
                                val orphanRow = orphanCheck.data
                                val debitCol = if (googleSheetsClient.getCellString(spreadsheetId, tabName, "L3") is Result.Success &&
                                    (googleSheetsClient.getCellString(spreadsheetId, tabName, "L3") as Result.Success).data.equals("Note", ignoreCase = true)) {
                                    SheetSchemaConstants.COL_LETTER_DEBIT_UUID
                                } else {
                                    SheetSchemaConstants.COL_LETTER_DEBIT_UUID_V1
                                }
                                val writeUuidRes = googleSheetsClient.updateCell(spreadsheetId, tabName, "$debitCol$orphanRow", txn.id)
                                if (writeUuidRes is Result.Success) {
                                    transactionDao.updateSyncState(txn.id, deliveredState(txnEntity), orphanRow)
                                    syncQueueDao.delete(item)
                                    syncedCount++
                                    continue
                                } else {
                                    val err = (writeUuidRes as Result.Error).exception
                                    if (failItem(item, txn, err, st)) break else continue
                                }
                            } else if (orphanCheck is Result.Error) {
                                val err = orphanCheck.exception
                                if (failItem(item, txn, err, st)) break else continue
                            }

                            // Gather open payables if shared
                            var openPayables = emptyList<LedgerPayable>()
                            val companionTokens = AccountingUtils.tokens(txn.companions)
                            if (!isRestoredRow && companionTokens.isNotEmpty() &&
                                !txn.companions.equals("Personal", ignoreCase = true)
                            ) {
                                val snapRes = googleSheetsClient.readLedgerSnapshot(spreadsheetId)
                                if (snapRes is Result.Success) {
                                    openPayables = snapRes.data.monthTabs.flatMap { month ->
                                        month.payables.map { p ->
                                            LedgerPayable(
                                                tab = month.tabName,
                                                row = p.rowNumber,
                                                uuid = p.uuid,
                                                dateIncurredSerial = p.dateIncurredSerial,
                                                timeSerial = p.timeSerial,
                                                paidBy = p.paidBy,
                                                whatFor = p.whatFor,
                                                amountOwed = p.amountIOwe,
                                                dateRepaidSerial = p.dateRepaidSerial,
                                                status = p.repaymentStatus
                                            )
                                        }
                                    }
                                } else if (snapRes is Result.Error) {
                                    val err = snapRes.exception
                                    if (failItem(item, txn, err, st)) break else continue
                                }
                            }

                            // 2.1: Rebuild sheet row from stored numbers (CUSTOM with myShare = txn.myShare)
                            val splitMode = if (companionTokens.isEmpty() || txn.companions.equals("Personal", ignoreCase = true)) {
                                com.financeautomation.core.model.SplitMode.JUST_ME
                            } else {
                                com.financeautomation.core.model.SplitMode.CUSTOM
                            }

                            plan = if (isRestoredRow) savedRowPlan(txn, tabName) else calculateSplitUseCase(
                                amount = txn.totalAmount,
                                merchant = txn.merchant,
                                category = txn.category,
                                account = txn.account,
                                splitMode = splitMode,
                                companions = companionTokens,
                                customShare = txn.myShare,
                                tripTag = txn.tripTag,
                                dateSerial = txn.dateSerial ?: com.financeautomation.core.utils.DateSerialUtils.toDateSerial(txn.timestamp),
                                timeSerial = txn.timeSerial ?: com.financeautomation.core.utils.DateSerialUtils.toTimeSerial(txn.timestamp),
                                tabName = tabName,
                                openPayables = openPayables,
                                nettingUseCase = nettingUseCase,
                                uuid = txn.id,
                                note = txn.note
                            )

                            // Store plan before writing anything to guarantee idempotent retries
                            val planJson = AccountingPlanJsonAdapter.toJson(
                                com.financeautomation.domain.usecase.StoredPlanReplay.withExpectedValues(
                                    plan, emptyList(), openPayables
                                )
                            )
                            syncQueueDao.updatePlanJson(item.id, planJson)
                        }

                        // A saved plan is checked against the sheet before it is sent again.
                        // The uuid lookup above already showed the row is absent when the plan was just built
                        val applyRes: Result<Int?> = if (item.planJson != null) {
                            when (val replayed = accountingSyncExecutor.replayStoredPlan(item.id, spreadsheetId, plan)) {
                                is Result.Success -> {
                                    val row = findDebitRow(spreadsheetId, tabName, txn.id)
                                    if (row is Result.Error) {
                                        Result.Error(row.exception)
                                    } else if (row is Result.Success && row.data != null) {
                                        row
                                    } else {
                                        // Row may have been moved to another month tab
                                        val tabs = googleSheetsClient.getSheetTabsWithIds(spreadsheetId)
                                        if (tabs is Result.Error) {
                                            Result.Error(tabs.exception)
                                        } else {
                                            var movedRow: Int? = null
                                            var readError: Throwable? = null
                                            if (tabs is Result.Success) {
                                                for (other in tabs.data.keys.filter { it != tabName && MONTH_TAB_PATTERN.matches(it) }) {
                                                    val found = findDebitRow(spreadsheetId, other, txn.id)
                                                    if (found is Result.Error) {
                                                        readError = found.exception
                                                        break
                                                    } else if (found is Result.Success && found.data != null) {
                                                        movedRow = found.data
                                                        break
                                                    }
                                                }
                                            }
                                            if (readError != null) {
                                                Result.Error(Exception(readError))
                                            } else {
                                                Result.Success(movedRow)
                                            }
                                        }
                                    }
                                }
                                is Result.Error -> Result.Error(replayed.exception)
                                is Result.Loading -> Result.Loading
                            }
                        } else {
                            applyPlan(spreadsheetId, plan, knownAbsent = if (item.planJson == null) setOf(txn.id) else emptySet())
                        }
                        if (applyRes is Result.Success) {
                            val rowIndex = applyRes.data ?: txn.sheetRowIndex
                            transactionDao.updateSyncState(txn.id, deliveredState(txnEntity), rowIndex)
                            syncQueueDao.delete(item)
                            syncedCount++
                            deliveredMonths.add(java.time.YearMonth.from(Instant.ofEpochMilli(txn.timestamp).atZone(sheetTimeZone)))
                        } else {
                            val err = (applyRes as Result.Error).exception
                            if (failItem(item, txn, err, st)) break else continue
                        }
                    }
                    SyncQueueEntity.OP_UPDATE -> {
                        val cachedRow = txn.sheetRowIndex
                        var targetRow: Int? = null

                        if (cachedRow != null && cachedRow >= 4) {
                            val cellUuidRes = googleSheetsClient.getCellString(spreadsheetId, tabName, "${SheetSchemaConstants.COL_LETTER_DEBIT_UUID}$cachedRow")
                            if (cellUuidRes is Result.Success && cellUuidRes.data.equals(txn.id, ignoreCase = true)) {
                                targetRow = cachedRow
                            } else {
                                val v1Res = googleSheetsClient.getCellString(spreadsheetId, tabName, "${SheetSchemaConstants.COL_LETTER_DEBIT_UUID_V1}$cachedRow")
                                if (v1Res is Result.Success && v1Res.data.equals(txn.id, ignoreCase = true)) {
                                    targetRow = cachedRow
                                }
                            }
                        }

                        var updateTab = tabName
                        if (targetRow == null) {
                            val scanRes = findDebitRow(spreadsheetId, tabName, txn.id)
                            if (scanRes is Result.Error) {
                                // A network or server error is not "row not found": retry later
                                if (failItem(item, txn, scanRes.exception, st)) break else continue
                            }
                            targetRow = (scanRes as Result.Success).data
                        }

                        if (targetRow == null) {
                            // Not in the computed month tab: the date may have been moved to another month. Look in every month tab.
                            val tabsRes = googleSheetsClient.getSheetTabsWithIds(spreadsheetId)
                            if (tabsRes is Result.Error) {
                                if (failItem(item, txn, tabsRes.exception, st)) break else continue
                            }
                            var scanFailure: Throwable? = null
                            for (other in (tabsRes as Result.Success).data.keys.filter { it != tabName && MONTH_TAB_PATTERN.matches(it) }) {
                                val r = findDebitRow(spreadsheetId, other, txn.id)
                                if (r is Result.Error) {
                                    scanFailure = r.exception
                                    break
                                }
                                val found = (r as Result.Success).data
                                if (found != null) {
                                    updateTab = other
                                    targetRow = found
                                    break
                                }
                            }
                            if (scanFailure != null) {
                                if (failItem(item, txn, scanFailure, st)) break else continue
                            }
                        }

                        if (targetRow == null) {
                            markPermanentFailure(
                                item, com.financeautomation.data.remote.SheetNotFoundException("", "Sheet changed: the row was not found"),
                                "Sheet changed: the row was not found"
                            )
                            continue
                        }

                        when (val delivery = deliverExpenseUpdate(spreadsheetId, updateTab, targetRow, item, txn)) {
                            is UpdateDelivery.Done -> {
                                applyDeliveredUpdate(txn.id, targetRow, delivery)
                                syncQueueDao.delete(item)
                                syncedCount++
                            }
                            is UpdateDelivery.Refused -> refuseExpenseUpdate(item, txn.id, targetRow, delivery)
                            is UpdateDelivery.Failed -> {
                                if (failItem(item, txn, delivery.error, st)) break else continue
                            }
                        }
                    }
                    SyncQueueEntity.OP_VOID -> {
                        val voidReq = AccountingRequestJsonAdapter.voidExpenseRequestFromJson(item.payloadJson)
                        // A plan stored by an older build is not reused: its row numbers may point at other rows now
                        when (val outcome = deliverVoid(googleSheetsClient, spreadsheetId, tabName, txn, voidReq)) {
                            is VoidDelivery.Done -> {
                                applyDeliveredVoid(txn.id, voidReq, outcome)
                                syncQueueDao.delete(item)
                                if (outcome.wrote) syncedCount++
                            }
                            is VoidDelivery.Blocked -> {
                                val undoRes = undoBlockedVoid(txn.id, voidReq, outcome)
                                if (undoRes is Result.Error) {
                                    val err = undoRes.exception
                                    if (failItem(item, txn, err, st)) break else continue
                                } else {
                                    syncQueueDao.delete(item)
                                }
                            }
                            is VoidDelivery.Failed -> {
                                if (failItem(item, txn, outcome.error, st)) break else continue
                            }
                        }
                    }
                }
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    Diagnostics.record("TransactionRepositoryImpl", "${e.javaClass.simpleName}: sync item ${item.id} (${item.operationType}) failed: ${e.message}")
                    failItem(item, null, e, st)
                    continue
                }
            }

            enqueueCatchUpCarries(deliveredMonths)
            if (st.authExpired) {
                Result.Error(com.financeautomation.data.remote.AuthExpiredException("Sign-in expired; the queue is paused until you reconnect"))
            } else if (st.transportFailure) {
                Result.Error(com.financeautomation.data.remote.GoogleSheetsException("Transport failure occurred during synchronization; scheduled for exponential backoff retry"))
            } else {
                val recRes = reconcileIfDue(userInitiated, queueHadWork = syncedCount > 0)
                if (syncedCount > 0) {
                    preferencesRepository?.setLastSyncTimestamp(clock())
                }
                if (syncedCount == 0 && recRes is Result.Error) {
                    Result.Error(recRes.exception)
                } else {
                    Result.Success(syncedCount)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.Error(e)
        }
    }
}

    private val lastSeenModified = java.util.concurrent.ConcurrentHashMap<String, String>()

    private suspend fun reconcileSpreadsheetId(): String? {
        val currentYear = java.time.ZonedDateTime.now(sheetTimeZone).year
        return when (val res = workbookResolver?.resolveForYear(currentYear)) {
            is Result.Success -> res.data
            else -> preferencesRepository?.getSpreadsheetIdSync()
        }
    }

    /** The month tabs a routine reconcile reads: the previous one, the current one, and the next one (if carried early), in Asia/Kolkata. */
    private fun recentTabs(): Set<String> {
        val now = Instant.ofEpochMilli(clock()).atZone(sheetTimeZone)
        return setOf(now.minusMonths(1), now, now.plusMonths(1)).map { it.format(DateTimeFormatter.ofPattern("MMMyy", Locale.US)) }.toSet()
    }

    /**
     * Runs a reconcile only when it is worth the read quota: the minimum interval has passed (a user action may bypass
     * it once a minute), and either this run delivered queue items or the Drive modified time changed.
     */
    private suspend fun reconcileIfDue(force: Boolean, queueHadWork: Boolean): Result<Int>? {
        if (!readGate.canRun(RECONCILE_KEY, SheetsReadGate.RECONCILE_INTERVAL_MS, force)) return null
        val id = reconcileSpreadsheetId() ?: return null
        val provider = modifiedTimeProvider
        var modified: String? = null
        if (provider != null) {
            val checked = provider(id)
            if (checked is Result.Error && checked.exception is com.financeautomation.data.remote.SheetNotFoundException) {
                // Binned or deleted. Forgetting today's check makes the next sync find or create the workbook,
                // and the refill that follows copies everything this device holds, including what was just sent
                val year = Instant.ofEpochMilli(clock()).atZone(sheetTimeZone).year
                preferencesRepository?.setPreference(
                    com.financeautomation.domain.repository.PreferencesRepository.keyLastWorkbookVerifiedDate(year),
                    null,
                    isDirty = false
                )
                Diagnostics.record("WorkbookRecovery", "WORKBOOK_GONE")
                requestSync()
                return null
            }
            modified = (checked as? Result.Success)?.data
            val unchanged = modified != null && modified == lastSeenModified[id]
            if (unchanged && !queueHadWork && !force) return null
        }
        if (!readGate.tryAcquire(RECONCILE_KEY, SheetsReadGate.RECONCILE_INTERVAL_MS, force)) return null
        val res = reconcileWithSheet(id)
        if (res is Result.Success && modified != null) lastSeenModified[id] = modified
        return res
    }

    override suspend fun reconcileAllMonths(): Result<Int> = withContext(ioDispatcher) {
        if (!readGate.tryAcquire(CHECK_ALL_MONTHS_KEY, CHECK_ALL_MONTHS_COOLDOWN_MS, force = false)) {
            return@withContext Result.Error("Please wait 10 minutes before checking all months again")
        }
        val spreadsheetId = reconcileSpreadsheetId() ?: return@withContext Result.Success(0)
        reconcileWithSheet(spreadsheetId, allTabs = true)
    }

    /** [tabs] limits the read; the default is the current and the previous month. [allTabs] bypasses filtering. */
    suspend fun reconcileWithSheet(
        targetSpreadsheetId: String? = null,
        tabs: Set<String>? = null,
        allTabs: Boolean = false
    ): Result<Int> = when (val res = reconcileWithSheetOutcome(targetSpreadsheetId, tabs, allTabs)) {
        is Result.Success -> Result.Success(res.data.reconciled)
        is Result.Error -> Result.Error(res.exception)
        is Result.Loading -> Result.Loading
    }

    /**
     * The sheet is the source of truth and Room is a cache: this updates local rows from the sheet, imports sheet rows
     * missing locally, rebuilds payables and removes synced local rows the sheet no longer holds (see
     * [pruneMissingFromSheet]). The outcome carries how many entries were pruned.
     */
    suspend fun reconcileWithSheetOutcome(
        targetSpreadsheetId: String? = null,
        tabs: Set<String>? = null,
        allTabs: Boolean = false
    ): Result<ReconcileOutcome> = withContext(ioDispatcher) {
        try {
            val sheets = googleSheetsClient ?: return@withContext Result.Success(ReconcileOutcome(0))
            val tDao = resolveTransactionDao()
            val pDao = resolvePayableDao()

            val spreadsheetId = targetSpreadsheetId ?: reconcileSpreadsheetId()
                ?: return@withContext Result.Success(ReconcileOutcome(0))

            try {
                resolveSubscriptionsSheetSyncCoordinator()?.syncSubscriptionsTab(spreadsheetId)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Diagnostics.record("TransactionRepository", "syncSubscriptionsTab: ${e.javaClass.simpleName}")
            }
            try {
                resolveTripsSheetSyncCoordinator()?.syncTripsTab(spreadsheetId)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Diagnostics.record("TransactionRepository", "syncTripsTab: ${e.javaClass.simpleName}")
            }

            // Only rows that were fully delivered before the read began can be judged missing: a row delivered while
            // the read was running may simply be newer than the snapshot
            val pruneCandidates = collectPruneCandidates()

            val snapRes = if (allTabs) {
                sheets.readLedgerSnapshot(spreadsheetId)
            } else {
                val readTabs = (tabs ?: recentTabs()).map { it.lowercase() }.toSet()
                sheets.readLedgerSnapshot(spreadsheetId) { it.lowercase() in readTabs }
            }
            if (snapRes is Result.Error) {
                return@withContext Result.Error(snapRes.exception)
            }
            val snapshot = (snapRes as Result.Success).data
            var reconciledCount = 0
            // Ids of local rows the sheet holds (matched by uuid, or by tab and row for a sheet row without a uuid)
            val seenLocalIds = mutableSetOf<String>()
            var prunedCount = 0
            var manyMissing = false

            val remotePayables = mutableListOf<PayableEntity>()
            val allQueued = resolveSyncQueueDao().getAllQueueFlow().first()
            val queuedIds = allQueued
                .filterNot { it.status == SyncQueueEntity.STATUS_FAILED && isRefusedEdit(it) }
                .map { it.transactionId }
                .toSet()

            runInDbTransaction {
                for (month in snapshot.monthTabs) {
                    for (sheetDebit in month.debits) {
                        val uuid = sheetDebit.uuid
                        // Row number matching is only safe for a sheet row without a uuid. A row that carries a uuid
                        // we do not know belongs to another transaction, even when its row number is cached locally.
                        val localTxn = if (!uuid.isNullOrBlank()) {
                            tDao.getById(uuid)
                        } else {
                            tDao.getByTabAndSheetRowIndex(month.tabName, sheetDebit.rowNumber)
                        }

                        if (localTxn != null) seenLocalIds.add(localTxn.id)

                        // A change this device has not delivered yet is newer than the sheet: never overwrite it.
                        // A refused failed edit has already completed refusal handling and is not waiting to be delivered,
                        // so subsequent sheet updates can be received without losing the failed card or resending it.
                        if (localTxn != null) {
                            val valuesDiffer = localTxn.totalAmount != sheetDebit.totalAmount ||
                                localTxn.merchant != sheetDebit.description ||
                                localTxn.category != sheetDebit.category ||
                                localTxn.myShare != sheetDebit.myShare ||
                                localTxn.owedToMe != sheetDebit.owedToMe ||
                                localTxn.status != sheetDebit.status ||
                                localTxn.companions != sheetDebit.companions
                            val isRefusedOnly = allQueued.any { it.transactionId == localTxn.id && isRefusedEdit(it) } &&
                                allQueued.none { it.transactionId == localTxn.id && it.status != SyncQueueEntity.STATUS_FAILED }
                            val unsyncedEdit = localTxn.syncState == SyncState.PENDING.name && valuesDiffer && !isRefusedOnly
                            if (localTxn.id in queuedIds || unsyncedEdit) continue
                        }

                        if (localTxn != null) {
                            val newTotal = sheetDebit.totalAmount
                            val newMerchant = sheetDebit.description
                            val newCategory = sheetDebit.category
                            val newMyShare = sheetDebit.myShare
                            val newOwed = sheetDebit.owedToMe
                            val newStatus = sheetDebit.status
                            val newCompanions = sheetDebit.companions
                            val newRow = sheetDebit.rowNumber

                            if (localTxn.totalAmount != newTotal ||
                                localTxn.merchant != newMerchant ||
                                localTxn.category != newCategory ||
                                localTxn.myShare != newMyShare ||
                                localTxn.owedToMe != newOwed ||
                                localTxn.status != newStatus ||
                                localTxn.companions != newCompanions ||
                                localTxn.sheetRowIndex != newRow
                            ) {
                                tDao.update(
                                    localTxn.copy(
                                        totalAmount = newTotal,
                                        merchant = newMerchant,
                                        category = newCategory,
                                        myShare = newMyShare,
                                        owedToMe = newOwed,
                                        status = newStatus,
                                        companions = newCompanions,
                                        sheetRowIndex = newRow,
                                        syncState = SyncState.SYNCED.name
                                    )
                                )
                                reconciledCount++
                            }
                        } else {
                            // A voided row on the sheet is history; never import it as a new local row
                            if (sheetDebit.description.startsWith("[Void]", ignoreCase = true) ||
                                sheetDebit.status.orEmpty().equals("Void", ignoreCase = true)
                            ) {
                                continue
                            }
                            // 2.7: Sheet as source of truth: import debits by UUID into Room when local DB empty
                            val effectiveUuid = if (!uuid.isNullOrBlank()) uuid else "sheet_${month.tabName}_${sheetDebit.rowNumber}"
                            val existingByEffective = tDao.getById(effectiveUuid)
                            if (existingByEffective != null) {
                                // The sheet holds this row even when its date points at another month's tab (a carried
                                // copy keeps the original date), so it must not be judged missing
                                seenLocalIds.add(existingByEffective.id)
                                tDao.update(
                                    existingByEffective.copy(
                                        totalAmount = sheetDebit.totalAmount,
                                        merchant = sheetDebit.description,
                                        category = sheetDebit.category,
                                        myShare = sheetDebit.myShare,
                                        owedToMe = sheetDebit.owedToMe,
                                        status = sheetDebit.status,
                                        companions = sheetDebit.companions,
                                        sheetRowIndex = sheetDebit.rowNumber,
                                        syncState = SyncState.SYNCED.name
                                    )
                                )
                                reconciledCount++
                            } else {
                                val effectiveDateSerial = sheetDebit.dateSerial ?: DateSerialUtils.toDateSerial(System.currentTimeMillis())
                                val effectiveTimeSerial = sheetDebit.timeSerial ?: DateSerialUtils.toTimeSerial(System.currentTimeMillis())
                                val ld = DateSerialUtils.fromDateSerial(effectiveDateSerial)
                                val lt = DateSerialUtils.fromTimeSerial(effectiveTimeSerial)
                                val txnTimestamp = ld.atTime(lt).atZone(sheetTimeZone).toInstant().toEpochMilli()

                                val imported = TransactionEntity(
                                    id = effectiveUuid,
                                    timestamp = txnTimestamp,
                                    dateSerial = effectiveDateSerial,
                                    timeSerial = effectiveTimeSerial,
                                    merchant = sheetDebit.description.ifBlank { "Expense" },
                                    category = sheetDebit.category.ifBlank { com.financeautomation.core.constants.CategoryConstants.CATEGORY_OTHER },
                                    account = sheetDebit.account.ifBlank { "Cash" },
                                    totalAmount = sheetDebit.totalAmount,
                                    myShare = sheetDebit.myShare,
                                    owedToMe = sheetDebit.owedToMe,
                                    companions = sheetDebit.companions.orEmpty().ifBlank { "Personal" },
                                    status = sheetDebit.status.orEmpty().ifBlank { com.financeautomation.core.model.TransactionStatus.PERSONAL.value },
                                    tripTag = sheetDebit.tripTag.orEmpty(),
                                    sheetRowIndex = sheetDebit.rowNumber,
                                    syncState = SyncState.SYNCED.name,
                                    reviewState = ReviewState.CONFIRMED.name
                                )
                                tDao.insert(imported)
                                reconciledCount++
                            }
                        }
                    }

                    for (sheetPayable in month.payables) {
                        val pUuid = sheetPayable.uuid ?: continue
                        remotePayables.add(
                            PayableEntity(
                                uuid = pUuid,
                                dateIncurredSerial = sheetPayable.dateIncurredSerial,
                                timeSerial = sheetPayable.timeSerial,
                                paidBy = sheetPayable.paidBy,
                                whatFor = sheetPayable.whatFor,
                                amountIOwe = sheetPayable.amountIOwe,
                                dateRepaidSerial = sheetPayable.dateRepaidSerial,
                                repaymentStatus = sheetPayable.repaymentStatus,
                                tabName = month.tabName,
                                sheetRowIndex = sheetPayable.rowNumber,
                                updatedAt = System.currentTimeMillis()
                            )
                        )
                    }
                }

                if (pDao != null) {
                    val remoteUuids = remotePayables.map { it.uuid }.toSet()
                    val localPayables = pDao.getAll()
                    // Only tabs that were read can tell us a payable is gone
                    val readTabNames = snapshot.monthTabs.map { it.tabName.lowercase() }.toSet()
                    var debtSyncRemoved = 0
                    for (local in localPayables) {
                        if (local.tabName.lowercase() in readTabNames && !remoteUuids.contains(local.uuid)) {
                            pDao.deleteByUuid(local.uuid)
                            debtSyncRemoved++
                        }
                    }
                    if (debtSyncRemoved > 0) {
                        Diagnostics.record("TransactionRepository", "SHEET_DEBT_SYNC removed=$debtSyncRemoved")
                    }
                    if (remotePayables.isNotEmpty()) {
                        pDao.upsertAll(remotePayables)
                    }
                }
            }

            for (month in snapshot.monthTabs) {
                for (sheetInflow in month.inflows) {
                    sheetInflow.uuid?.takeIf { it.isNotBlank() }?.let { seenLocalIds.add(it) }
                }
            }
            reconciledCount += importMissingIncome(snapshot)
            val prune = pruneMissingFromSheet(spreadsheetId, snapshot, seenLocalIds, pruneCandidates)
            prunedCount = prune.pruned
            manyMissing = prune.manyMissing

            preferencesRepository?.setLastSyncTimestamp(clock())
            Result.Success(ReconcileOutcome(reconciledCount, prunedCount, manyMissing))
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            com.financeautomation.core.utils.Diagnostics.record(
                "TransactionRepositoryImpl",
                "reconcileWithSheet failed: ${e.message}"
            )
            Result.Error(e)
        }
    }

    /**
     * Adds income the sheet holds and this phone does not, as on a new install. Only rows carrying an id are read, so
     * a row can never come in twice. A void row stays away, and so does an id with anything still waiting to be sent.
     */
    private suspend fun importMissingIncome(snapshot: LedgerWorkbookSnapshot): Int {
        val dao = resolveInflowDao() ?: return 0
        val waiting = resolveSyncQueueDao().getAllQueueFlow().first().map { it.transactionId }.toSet()
        var added = 0
        for (row in snapshot.monthTabs.flatMap { it.inflows }) {
            val id = row.uuid?.takeIf { it.isNotBlank() } ?: continue
            val date = row.dateSerial ?: continue
            if (row.amountReceived <= 0.0 || row.reason.startsWith("[Void] ")) continue
            if (id in waiting || dao.getById(id) != null) continue
            val timestamp = java.time.LocalDateTime.of(
                DateSerialUtils.fromDateSerial(date), DateSerialUtils.fromTimeSerial(row.timeSerial ?: 0.0)
            ).atZone(sheetTimeZone).toInstant().toEpochMilli()
            dao.insert(
                InflowEntity(
                    id = id,
                    timestamp = timestamp,
                    amount = row.amountReceived,
                    account = row.account,
                    inflowType = row.inflowType,
                    source = row.sender,
                    note = row.reason,
                    createdAt = timestamp,
                    status = "CONFIRMED"
                )
            )
            // It settled earlier debts, which a void cannot reopen: the same block as on the phone that logged it
            if (row.linkedDebits.isNotBlank()) {
                preferencesRepository?.setPreference(SettledInflowMarker.key(id), "1", isDirty = false)
            }
            added++
        }
        return added
    }

    private class PruneCandidates(
        val transactions: Map<String, TransactionEntity>,
        val inflows: Map<String, InflowEntity>,
        /** Debts with no month recorded and nothing waiting to be sent. */
        val unplacedPayables: Map<String, PayableEntity>
    )

    private class PruneResult(val pruned: Int, val manyMissing: Boolean)

    /** True for a row the sheet has acknowledged: delivered, confirmed, with a sheet row, and no pending change. */
    private fun isDeliveredAndSettled(t: TransactionEntity): Boolean {
        if (t.sheetRowIndex == null || t.reviewState != ReviewState.CONFIRMED.name) return false
        return t.syncState == SyncState.SYNCED.name ||
            (t.syncState == SyncState.VOID.name && t.status.equals(TransactionStatus.VOID.value, ignoreCase = true))
    }

    /**
     * Local rows that could be judged missing from the sheet: fully synced and with nothing in the sync queue in any
     * state. Taken before the sheet is read, so a row delivered while the read runs is never a candidate.
     */
    private suspend fun collectPruneCandidates(): PruneCandidates {
        val queued = resolveSyncQueueDao().getAllQueueFlow().first().map { it.transactionId }.toSet()
        val txns = resolveTransactionDao().getTransactionsFlow().first()
            .filter { it.id !in queued && isDeliveredAndSettled(it) }
            .associateBy { it.id }
        val inflows = resolveInflowDao()?.getAllInflows()?.first().orEmpty()
            .filter {
                it.id !in queued &&
                    (it.status.equals("CONFIRMED", ignoreCase = true) || it.status.equals("VOID", ignoreCase = true))
            }
            .associateBy { it.id }
        val unplacedPayables = resolvePayableDao()?.getAll().orEmpty()
            .filter { it.tabName.isBlank() && it.uuid !in queued }
            .associateBy { it.uuid }
        return PruneCandidates(txns, inflows, unplacedPayables)
    }

    private fun tabNameOf(timestamp: Long): String =
        Instant.ofEpochMilli(timestamp).atZone(sheetTimeZone).format(DateTimeFormatter.ofPattern("MMMyy", Locale.US)).lowercase()

    private fun tabNameOfSerial(dateSerial: Int): String =
        DateSerialUtils.fromDateSerial(dateSerial).format(DateTimeFormatter.ofPattern("MMMyy", Locale.US)).lowercase()

    /**
     * Removes synced local rows (expenses and income) that the sheet no longer holds, after a read that succeeded for
     * every tab asked for. Nothing is removed when:
     * - a workbook replacement is still being requeued, or the workbook is not one that already acknowledged this
     *   device's rows (the confirmed workbook marker differs, or there is none and no local row was found in it);
     * - the row is queued, pending, failed, in review or edited since the read began;
     * - the row belongs to a month tab that was not part of the read.
     * Safety brake: more than half of the synced rows and more than [PRUNE_BRAKE_MIN_ROWS] missing at once is held
     * back and flagged instead. Payables rebuild from the sheet in the same reconcile; people balances and trip
     * totals are derived from the remaining rows; a paid subscription cycle that pointed at a removed row is closed.
     * A debt with no month recorded is outside that rebuild: it is removed here when nothing is waiting to be sent,
     * the month it was incurred was read, and no row read from the sheet carries its id.
     */
    private suspend fun pruneMissingFromSheet(
        spreadsheetId: String,
        snapshot: com.financeautomation.data.remote.LedgerWorkbookSnapshot,
        seenLocalIds: Set<String>,
        candidates: PruneCandidates
    ): PruneResult {
        val prefs = preferencesRepository ?: return PruneResult(0, false)
        val confirmed = prefs.getPreference(PreferencesRepository.KEY_LEDGER_CONFIRMED_WORKBOOK_ID)
        val requeuePending = !prefs.getPreference(PreferencesRepository.KEY_WORKBOOK_REQUEUE_PENDING_YEAR).isNullOrBlank()
        val matched = candidates.transactions.keys.count { it in seenLocalIds } +
            candidates.inflows.keys.count { it in seenLocalIds }

        val allowed = !requeuePending &&
            (confirmed == spreadsheetId || (confirmed.isNullOrBlank() && matched > 0))

        val gate = when {
            requeuePending -> "requeue"
            allowed -> "open"
            else -> "unconfirmed"
        }

        val sheetPayableIds = snapshot.monthTabs.flatMap { month -> month.payables.mapNotNull { it.uuid?.takeIf { u -> u.isNotBlank() } } }.toSet()
        val pDao = resolvePayableDao()
        if (pDao != null) {
            val pendingDebts = pDao.getPending()
            val notInSheet = pendingDebts.filter { it.uuid !in sheetPayableIds }
            if (notInSheet.isNotEmpty()) {
                val queuedNow = resolveSyncQueueDao().getAllQueueFlow().first().map { it.transactionId }.toSet()
                var loggedDebtCount = 0
                for (debt in notInSheet.take(10)) {
                    val recorded = when {
                        debt.tabName.isBlank() -> "none"
                        THREE_LETTER_TWO_DIGIT_PATTERN.matches(debt.tabName) -> debt.tabName
                        else -> "other"
                    }
                    val serial = debt.dateIncurredSerial
                    val incurred = if (serial != null && serial > 0) {
                        try {
                            DateSerialUtils.fromDateSerial(serial).format(DateTimeFormatter.ofPattern("MMMyy", Locale.US))
                        } catch (_: Exception) {
                            "none"
                        }
                    } else {
                        "none"
                    }
                    val queued = if (debt.uuid in queuedNow) "yes" else "no"
                    val status = if (debt.repaymentStatus.equals("partial", ignoreCase = true)) "partial" else "pending"
                    Diagnostics.record(
                        "TransactionRepository",
                        "DEBT_NOT_IN_SHEET recorded=$recorded incurred=$incurred queued=$queued status=$status gate=$gate"
                    )
                    loggedDebtCount++
                }
                if (loggedDebtCount > 0) {
                    val readTabNames = snapshot.monthTabs.joinToString(",") { it.tabName }
                    Diagnostics.record("TransactionRepository", "DEBT_NOT_IN_SHEET_READ tabs=$readTabNames")
                }
            }
        }

        // A workbook that holds some of our rows has acknowledged them; from the next pass it may be pruned against
        if (!requeuePending && matched > 0 && confirmed != spreadsheetId) {
            prefs.setPreference(PreferencesRepository.KEY_LEDGER_CONFIRMED_WORKBOOK_ID, spreadsheetId, isDirty = false)
        }
        if (!allowed) return PruneResult(0, false)

        val readTabs = snapshot.monthTabs.map { it.tabName.lowercase() }.toSet()
        var missingTxns = candidates.transactions.values
            .filter { tabNameOf(it.timestamp) in readTabs && it.id !in seenLocalIds }
        var missingInflows = candidates.inflows.values
            .filter { tabNameOf(it.timestamp) in readTabs && it.id !in seenLocalIds }
        var missingPayables = candidates.unplacedPayables.values.filter { debt ->
            val serial = debt.dateIncurredSerial
            serial != null && tabNameOfSerial(serial) in readTabs && debt.uuid !in sheetPayableIds
        }
        // A row's date does not say which tab holds it (a carried copy, or a date changed after delivery). Before
        // anything is removed, the tabs left out of this read are checked; if they cannot be read, nothing is removed.
        if (missingTxns.isNotEmpty() || missingInflows.isNotEmpty() || missingPayables.isNotEmpty()) {
            val sheets = googleSheetsClient ?: return PruneResult(0, false)
            val rest = sheets.readLedgerSnapshot(spreadsheetId) { it.lowercase() !in readTabs }
            if (rest !is Result.Success || !rest.data.isComplete) return PruneResult(0, false)
            val elsewhere = rest.data.monthTabs.filter { it.tabName.lowercase() !in readTabs }.flatMap { month ->
                month.debits.mapNotNull { it.uuid } + month.inflows.mapNotNull { it.uuid } +
                    month.payables.mapNotNull { it.uuid }
            }.toSet()
            missingTxns = missingTxns.filter { it.id !in elsewhere }
            missingInflows = missingInflows.filter { it.id !in elsewhere }
            missingPayables = missingPayables.filter { it.uuid !in elsewhere }
        }
        val missing = missingTxns.size + missingInflows.size
        val syncedTotal = candidates.transactions.size + candidates.inflows.size

        if (missing == 0 && missingPayables.isEmpty()) {
            prefs.setPreference(PreferencesRepository.KEY_SHEET_MANY_MISSING_FLAG, null, isDirty = false)
            return PruneResult(0, false)
        }
        if (missing * 2 > syncedTotal && missing > PRUNE_BRAKE_MIN_ROWS) {
            Diagnostics.record("TransactionRepository", "SHEET_PRUNE_HELD_BACK missing=$missing synced=$syncedTotal")
            prefs.setPreference(PreferencesRepository.KEY_SHEET_MANY_MISSING_FLAG, "1", isDirty = false)
            return PruneResult(0, true)
        }

        val tDao = resolveTransactionDao()
        val qDao = resolveSyncQueueDao()
        val iDao = resolveInflowDao()
        val removedTxnIds = mutableListOf<String>()
        val removedInflowIds = mutableListOf<String>()
        var removedPayables = 0
        val cycleDao = subscriptionCycleDao ?: databaseProvider?.invoke()?.subscriptionCycleDao()
        runInDbTransaction {
            val queuedNow = qDao.getAllQueueFlow().first().map { it.transactionId }.toSet()
            for (candidate in missingTxns) {
                val current = tDao.getById(candidate.id) ?: continue
                // Changed or queued since the read began: it is no longer a settled row
                if (current != candidate || current.id in queuedNow) continue
                tDao.deleteById(current.id)
                qDao.deleteByTransactionId(current.id)
                removedTxnIds.add(current.id)
            }
            if (iDao != null) {
                for (candidate in missingInflows) {
                    val current = iDao.getById(candidate.id) ?: continue
                    if (current != candidate || current.id in queuedNow) continue
                    iDao.deleteById(current.id)
                    qDao.deleteByTransactionId(current.id)
                    removedInflowIds.add(current.id)
                }
            }
            if (pDao != null) {
                for (candidate in missingPayables) {
                    val current = pDao.getByUuid(candidate.uuid) ?: continue
                    if (current != candidate || current.uuid in queuedNow) continue
                    pDao.deleteByUuid(current.uuid)
                    removedPayables++
                }
            }
            if (cycleDao != null && removedTxnIds.isNotEmpty()) {
                removedTxnIds.chunked(SQLITE_IN_CHUNK).forEach { cycleDao.releaseTransactions(it, clock()) }
            }
        }
        removedInflowIds.forEach { prefs.setPreference(SettledInflowMarker.key(it), null, isDirty = false) }

        val pruned = removedTxnIds.size + removedInflowIds.size + removedPayables
        prefs.setPreference(PreferencesRepository.KEY_SHEET_MANY_MISSING_FLAG, null, isDirty = false)
        if (pruned > 0) {
            Diagnostics.record(
                "TransactionRepository",
                "SHEET_PRUNE removed=$pruned expenses=${removedTxnIds.size} income=${removedInflowIds.size} debts=$removedPayables"
            )
            val pending = prefs.getPreference(PreferencesRepository.KEY_SHEET_PRUNED_PENDING_COUNT)?.toIntOrNull() ?: 0
            prefs.setPreference(PreferencesRepository.KEY_SHEET_PRUNED_PENDING_COUNT, (pending + pruned).toString(), isDirty = false)
        }
        return PruneResult(pruned, false)
    }

    override suspend fun takeSheetPruneNotice(): com.financeautomation.domain.model.SheetPruneNotice = withContext(ioDispatcher) {
        val prefs = preferencesRepository ?: return@withContext com.financeautomation.domain.model.SheetPruneNotice()
        val pending = prefs.getPreference(PreferencesRepository.KEY_SHEET_PRUNED_PENDING_COUNT)?.toIntOrNull() ?: 0
        if (pending > 0) prefs.setPreference(PreferencesRepository.KEY_SHEET_PRUNED_PENDING_COUNT, null, isDirty = false)
        com.financeautomation.domain.model.SheetPruneNotice(
            pruned = pending,
            manyMissing = prefs.getPreference(PreferencesRepository.KEY_SHEET_MANY_MISSING_FLAG) == "1"
        )
    }

    private suspend fun applyPlan(
        spreadsheetId: String,
        plan: AccountingPlan,
        knownAbsent: Set<String> = emptySet()
    ): Result<Int?> {
        val sheets = googleSheetsClient ?: return Result.Error(IllegalStateException("GoogleSheetsClient unavailable"))
        var lastAppendedRow: Int? = null
        var debitRow: Int? = null

        // Step 1: Appends first (with UUID in second step)
        for (append in plan.appends) {
            val colUuid = when (append.table) {
                TableType.DEBIT -> SheetSchemaConstants.COL_LETTER_DEBIT_UUID
                TableType.INFLOW -> SheetSchemaConstants.COL_LETTER_INFLOW_UUID
                TableType.PAYABLE -> SheetSchemaConstants.COL_LETTER_PAYABLE_UUID
            }
            val existingCheck: Result<Int?> = if (append.uuid in knownAbsent) Result.Success(null) else {
                var found = sheets.findRowByUuid(spreadsheetId, append.tab, colUuid, append.uuid)
                val columnIsBeyondTheTab = found is Result.Error &&
                    found.exception.message?.contains("exceeds grid limits", ignoreCase = true) == true
                if (columnIsBeyondTheTab || (found is Result.Success && found.data == null)) {
                    val colUuidV1 = when (append.table) {
                        TableType.DEBIT -> SheetSchemaConstants.COL_LETTER_DEBIT_UUID_V1
                        TableType.INFLOW -> SheetSchemaConstants.COL_LETTER_INFLOW_UUID_V1
                        TableType.PAYABLE -> SheetSchemaConstants.COL_LETTER_PAYABLE_UUID_V1
                    }
                    found = sheets.findRowByUuid(spreadsheetId, append.tab, colUuidV1, append.uuid)
                }
                found
            }
            if (existingCheck is Result.Success && existingCheck.data != null) {
                val row = existingCheck.data
                lastAppendedRow = row
                if (append.table == TableType.DEBIT) debitRow = row
                continue
            } else if (existingCheck is Result.Error) {
                // Never append when we could not tell whether the row already exists: that can duplicate it
                return Result.Error(existingCheck.exception)
            }

            val appendRes = when (append.table) {
                TableType.DEBIT -> sheets.appendDebit(spreadsheetId, append.tab, append.cells, uuid = append.uuid)
                TableType.INFLOW -> sheets.appendInflow(spreadsheetId, append.tab, append.cells, uuid = append.uuid)
                TableType.PAYABLE -> sheets.appendPayable(spreadsheetId, append.tab, append.cells, uuid = append.uuid)
            }

            if (appendRes is Result.Success) {
                val row = appendRes.data
                lastAppendedRow = row
                if (append.table == TableType.DEBIT) debitRow = row
            } else {
                val err = (appendRes as Result.Error).exception
                return Result.Error(err)
            }
        }

        // Step 2: Apply edits with batchUpdateValues
        if (plan.edits.isNotEmpty()) {
            val rangesWithValues = plan.edits.map { edit ->
                "'${edit.tab}'!${edit.column}${edit.row}" to listOf(listOf(edit.value))
            }
            val editRes = sheets.batchUpdateValues(spreadsheetId, rangesWithValues.toMap())
            if (editRes is Result.Error) {
                return Result.Error(editRes.exception)
            }
        }

        // Step 3: Apply plan edits and settled references locally to Room database via executor
        accountingSyncExecutor.applyPlanToLocalDatabase(plan)

        return Result.Success(debitRow ?: lastAppendedRow)
    }

    /** Called once a credit reached the sheet: notes whether it settled any debt, from the plan stored on its queue row. */
    private suspend fun rememberIfCreditSettledDebts(queueId: Long, inflowId: String) {
        try {
            val planJson = resolveSyncQueueDao().getById(queueId)?.planJson ?: return
            if (AccountingPlanJsonAdapter.fromJson(planJson).settled.isNotEmpty()) {
                preferencesRepository?.setPreference(SettledInflowMarker.key(inflowId), "1", isDirty = false)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            com.financeautomation.core.utils.Diagnostics.record("TransactionRepositoryImpl", "${e.javaClass.simpleName}: settled marker")
        }
    }

    /**
     * A debt delivered to a month that is already over would stay there. One carry into the current month moves the
     * open rows of every earlier month of that workbook. A delivery into last year first needs January's carry, which
     * is the one that reads the previous workbook. Carrying is idempotent per row, so repeating one is harmless.
     */
    private suspend fun enqueueCatchUpCarries(deliveredMonths: Set<java.time.YearMonth>) {
        val current = java.time.YearMonth.from(Instant.ofEpochMilli(clock()).atZone(sheetTimeZone))
        val past = deliveredMonths.filter { it < current && it.year >= current.year - 1 }
        if (past.isEmpty()) return
        val wanted = linkedSetOf<Pair<String, String>>()
        if (current.monthValue != 1 && past.any { it.year < current.year }) {
            wanted.add(carryStep(java.time.YearMonth.of(current.year, 1)))
        }
        wanted.add(carryStep(current))
        val qDao = resolveSyncQueueDao()
        val waiting = qDao.getAllQueueFlow().first()
            .filter { it.operationType == SyncQueueEntity.OP_CARRY_FORWARD }
            .map { AccountingRequestJsonAdapter.carryForwardRequestFromJson(it.payloadJson) }
            .map { it.targetTab to it.sourceTab }
            .toSet()
        val accs = accountRepository?.getAllAccounts(includeArchived = false)?.map { it.name } ?: emptyList()
        val cats = categoryRepository?.getAllCategories(includeArchived = false)?.map { it.name } ?: emptyList()
        for ((target, source) in wanted) {
            if ((target to source) in waiting) continue
            val req = CarryForwardRequest(targetTab = target, sourceTab = source, accounts = accs, categories = cats)
            qDao.insert(
                SyncQueueEntity(
                    transactionId = "cf_${UUID.randomUUID().toString().replace("-", "").take(12)}",
                    operationType = SyncQueueEntity.OP_CARRY_FORWARD,
                    payloadJson = AccountingRequestJsonAdapter.carryForwardRequestToJson(req)
                )
            )
        }
        requestSync()
    }

    /**
     * Queues the update that takes one edit to the sheet. [before] is the local row the edit was made on. Edits that
     * are still waiting are folded into one item, which remembers every state the sheet may still show and every cell
     * the user changed. A refused edit is replaced and not remembered. An insert that has not run reads the local row
     * itself, so it needs no update.
     */
    private suspend fun queueExpenseUpdate(
        qDao: SyncQueueDao,
        entryId: String,
        before: TransactionEntity?,
        after: TransactionEntity
    ) {
        val queued = qDao.getAllQueueFlow().first().filter { it.transactionId == entryId }
        val inserts = queued.filter { it.operationType == SyncQueueEntity.OP_INSERT }
        if (inserts.any { it.planJson == null }) return
        // Voiding an expense that was never sent drops its insert, so undoing that void has to send it after all
        if (before != null && before.sheetRowIndex == null && inserts.isEmpty() &&
            before.status.equals(TransactionStatus.VOID.value, ignoreCase = true) &&
            !after.status.equals(TransactionStatus.VOID.value, ignoreCase = true) &&
            queued.none { it.operationType == SyncQueueEntity.OP_VOID }
        ) {
            qDao.insert(
                SyncQueueEntity(transactionId = entryId, operationType = SyncQueueEntity.OP_INSERT, payloadJson = entryId)
            )
            return
        }

        val updates = queued.filter { it.operationType == SyncQueueEntity.OP_UPDATE }
        val waiting = updates.filterNot { isRefusedEdit(it) }
        val payload = if (before == null) {
            entryId
        } else {
            val want = ExpenseRow.of(after.toDomain())
            val was = ExpenseRow.of(before.toDomain())
            val earlier = waiting.mapNotNull { PendingExpenseEditJsonAdapter.fromJson(it.payloadJson) }
            // A waiting item of an older build says nothing about what it changed, so all but the amounts count
            val unknown = if (earlier.size < waiting.size) {
                (0..ExpenseUpdateMerge.NOTE_COLUMN).toSet() - ExpenseUpdateMerge.MONEY_COLUMNS
            } else {
                emptySet()
            }
            // An insert already tried may leave the row exactly as it planned it
            val planned = inserts.mapNotNull { plannedExpenseRow(it, entryId) }
            PendingExpenseEditJsonAdapter.toJson(
                entryId,
                PendingExpenseEdit(
                    seen = (earlier.flatMap { it.seen } + planned + was).distinct(),
                    want = want,
                    changed = earlier.flatMap { it.changed }.toSet() + unknown +
                        ExpenseUpdateMerge.changedColumns(was, want)
                )
            )
        }
        updates.forEach { qDao.deleteById(it.id) }
        qDao.insert(
            SyncQueueEntity(transactionId = entryId, operationType = SyncQueueEntity.OP_UPDATE, payloadJson = payload)
        )
    }

    private suspend fun hasSettledDebts(inflowId: String): Boolean =
        preferencesRepository?.getPreference(SettledInflowMarker.key(inflowId)) == "1"

    private fun isCopyForNewWorkbook(item: SyncQueueEntity): Boolean =
        item.operationType == SyncQueueEntity.OP_INSERT && item.payloadJson.startsWith(RESTORE_ROW_PREFIX)

    private fun isRefusedEdit(item: SyncQueueEntity): Boolean =
        item.lastErrorKind == SyncErrorKind.EDIT_CARRIED.name ||
            item.lastErrorKind == SyncErrorKind.EDIT_SHEET_CHANGED.name

    private fun plannedExpenseRow(insert: SyncQueueEntity, entryId: String): ExpenseRow? {
        val planJson = insert.planJson ?: return null
        val cells = runCatching { AccountingPlanJsonAdapter.fromJson(planJson) }.getOrNull()
            ?.appends?.firstOrNull { it.table == TableType.DEBIT && it.uuid == entryId }?.cells
            ?: return null
        return ExpenseRow.fromCells(cells)
    }

    private sealed interface UpdateDelivery {
        /** [sheet] is the row as read, [written] the columns sent. */
        data class Done(val sheet: ExpenseRow, val written: Set<Int>) : UpdateDelivery
        data class Refused(val reason: EditBlockReason, val sheet: ExpenseRow) : UpdateDelivery
        data class Failed(val error: Throwable) : UpdateDelivery
    }

    /** Reads the row, decides what the waiting edit may still write, and writes only those cells. */
    private suspend fun deliverExpenseUpdate(
        spreadsheetId: String,
        tab: String,
        row: Int,
        item: SyncQueueEntity,
        local: Transaction
    ): UpdateDelivery {
        val sheets = googleSheetsClient ?: return UpdateDelivery.Failed(IllegalStateException("Sheets unavailable"))
        val read = sheets.getRangeValuesRaw(spreadsheetId, "'$tab'!A$row:L$row")
        if (read is Result.Error) return UpdateDelivery.Failed(read.exception)
        val sheetRow = ExpenseRow.fromCells((read as Result.Success).data.firstOrNull().orEmpty())
            ?: return UpdateDelivery.Failed(java.io.IOException("The expense row could not be read in full; nothing was written"))

        val edit = PendingExpenseEditJsonAdapter.fromJson(item.payloadJson)
        val want = edit?.want ?: ExpenseRow.of(local)
        val decision = if (edit != null) ExpenseUpdateMerge.decide(edit, sheetRow)
        else ExpenseUpdateMerge.decideWithoutHistory(want, sheetRow)

        return when (decision) {
            is ExpenseUpdateMerge.Outcome.Refused -> UpdateDelivery.Refused(decision.reason, sheetRow)
            is ExpenseUpdateMerge.Outcome.Write -> {
                var columns = decision.columns
                // An older item rewrites the note only when it differs, so an older layout is not changed for nothing
                if (edit == null && sheetRow.note == want.note) columns = columns - ExpenseUpdateMerge.NOTE_COLUMN
                if (ExpenseUpdateMerge.NOTE_COLUMN in columns) {
                    // A tab of the older layout has no Note column yet; it is added before a note is written
                    val ready = sheets.ensureMonthTabReady(spreadsheetId, tab)
                    if (ready is Result.Error) return UpdateDelivery.Failed(ready.exception)
                }
                if (columns.isNotEmpty()) {
                    val values = columns.sorted().associate { column ->
                        "'$tab'!${SheetSchemaConstants.columnLetter(column)}$row" to listOf(listOf<Any?>(want.cell(column)))
                    }
                    val written = sheets.batchUpdateValues(spreadsheetId, values)
                    if (written is Result.Error) return UpdateDelivery.Failed(written.exception)
                }
                UpdateDelivery.Done(sheetRow, columns)
            }
        }
    }

    /** After an update, the local row shows the sheet's amounts and status wherever the edit did not write them. */
    private suspend fun applyDeliveredUpdate(id: String, row: Int, done: UpdateDelivery.Done) {
        val dao = resolveTransactionDao()
        val current = dao.getById(id)
        if (current == null) {
            dao.updateSyncState(id, SyncState.SYNCED.name, row)
            return
        }
        val local = ExpenseRow.of(current.toDomain())
        val keepsSheetMoney = done.written.none { it in ExpenseUpdateMerge.MONEY_COLUMNS } &&
            !ExpenseUpdateMerge.sameMoney(local, done.sheet)
        val aligned = if (keepsSheetMoney) withSheetMoney(current, done.sheet) else current
        dao.update(aligned.copy(syncState = SyncState.SYNCED.name, sheetRowIndex = row))
    }

    private fun withSheetMoney(entity: TransactionEntity, sheet: ExpenseRow): TransactionEntity = entity.copy(
        totalAmount = sheet.total,
        companions = sheet.companions,
        myShare = sheet.myShare,
        owedToMe = sheet.owed,
        status = sheet.status.ifBlank { entity.status }
    )

    /**
     * Nothing was written. The local row takes the sheet's values, so the screen shows what is really there and the
     * next edit starts from it, and the item stays in the queue with the reason. Retrying it changes nothing.
     */
    private suspend fun refuseExpenseUpdate(
        item: SyncQueueEntity,
        id: String,
        row: Int,
        refused: UpdateDelivery.Refused
    ) {
        val dao = resolveTransactionDao()
        val qDao = resolveSyncQueueDao()
        val current = dao.getById(id)
        if (current != null) {
            val sheet = refused.sheet
            val date = sheet.dateSerial ?: current.dateSerial
            val time = sheet.timeSerial ?: current.timeSerial
            val moved = date != current.dateSerial ||
                kotlin.math.abs(time - current.timeSerial) >= AccountingUtils.LEGACY_TIME_SERIAL_TOLERANCE
            val mirrored = withSheetMoney(current, sheet).copy(
                timestamp = if (moved) {
                    java.time.LocalDateTime.of(DateSerialUtils.fromDateSerial(date), DateSerialUtils.fromTimeSerial(time))
                        .atZone(sheetTimeZone).toInstant().toEpochMilli()
                } else {
                    current.timestamp
                },
                dateSerial = date,
                timeSerial = time,
                account = sheet.account,
                merchant = sheet.description,
                tripTag = sheet.tripTag,
                category = sheet.category,
                note = sheet.note,
                syncState = SyncState.SYNCED.name,
                sheetRowIndex = row
            )
            dao.update(mirrored)
            val shown = ExpenseRow.of(mirrored.toDomain())
            qDao.update(
                item.copy(
                    payloadJson = PendingExpenseEditJsonAdapter.toJson(
                        id, PendingExpenseEdit(seen = listOf(shown), want = shown, changed = emptySet())
                    )
                )
            )
        }
        markPermanentFailure(item, EditBlockedException(refused.reason))
    }

    /**
     * True when [item] would change debts while an earlier entry that changes debts has a saved plan not yet finished,
     * whether it is waiting to retry or failed. Writing or carrying those debts first could make what the earlier
     * entry already saved impossible to prove, so [item] waits until that entry is sent or discarded. Waiting costs
     * no retry. Entries that change no debt never wait.
     */
    private suspend fun waitsForUnfinishedPlan(item: SyncQueueEntity): Boolean {
        val changesDebts = when (item.operationType) {
            SyncQueueEntity.OP_LOG_CREDIT,
            SyncQueueEntity.OP_LOG_PAYABLE,
            SyncQueueEntity.OP_LOG_REPAYMENT,
            SyncQueueEntity.OP_CARRY_FORWARD,
            SyncQueueEntity.OP_VOID,
            SyncQueueEntity.OP_VOID_INFLOW -> true
            SyncQueueEntity.OP_INSERT -> {
                val companions = resolveTransactionDao().getById(item.transactionId)?.companions
                AccountingUtils.tokens(companions).isNotEmpty() && !companions.equals("Personal", ignoreCase = true)
            }
            // An edit of amounts can change what an unfinished entry expects to find
            SyncQueueEntity.OP_UPDATE -> PendingExpenseEditJsonAdapter.fromJson(item.payloadJson)
                ?.changed?.any { it in ExpenseUpdateMerge.MONEY_COLUMNS } == true
            else -> false
        }
        if (!changesDebts) return false
        val allQ = resolveSyncQueueDao().getAllQueueFlow().first()
        val blocker = allQ.firstOrNull { other ->
            val earlier = other.createdAt < item.createdAt || (other.createdAt == item.createdAt && other.id < item.id)
            earlier && holdsDebtPlan(other)
        }
        if (blocker != null) {
            if (blocker.status == SyncQueueEntity.STATUS_FAILED) {
                val detail = "Waiting behind an earlier failed entry that was only partly sent. Discard or retry that entry first."
                resolveSyncQueueDao().setStatusError(item.id, SyncQueueEntity.STATUS_FAILED, item.retryCount, SyncErrorKind.WAITING_ON_FAILED.name, detail)
            }
            return true
        }
        return false
    }

    private fun holdsDebtPlan(item: SyncQueueEntity): Boolean {
        val savesPlans = item.operationType == SyncQueueEntity.OP_LOG_CREDIT ||
            item.operationType == SyncQueueEntity.OP_LOG_PAYABLE ||
            item.operationType == SyncQueueEntity.OP_LOG_REPAYMENT ||
            item.operationType == SyncQueueEntity.OP_INSERT
        val planJson = item.planJson
        if (!savesPlans || planJson == null) return false
        return runCatching { AccountingPlanJsonAdapter.fromJson(planJson).edits.isNotEmpty() }.getOrDefault(false)
    }

    private class RunState {
        var transportFailure = false
        var authExpired = false
        val failedIds = mutableSetOf<String>()
    }

    /**
     * Records the outcome of one failed queue item and returns true when the whole run must stop.
     *
     * - Expired sign-in: nothing is damaged, the item stays as it was and is marked AUTH_EXPIRED so the reconnect
     *   message can show; the run stops and resumes after sign-in.
     * - Retryable (network, 5xx, 408, 429, rate-limit 403): one retry is counted; later items of the same
     *   transaction wait, unrelated items still run unless the whole run should back off.
     * - Anything else is permanent for this item.
     */
    private suspend fun failItem(item: SyncQueueEntity, txn: Transaction?, err: Throwable, st: RunState): Boolean {
        val qDao = resolveSyncQueueDao()
        if (err is com.financeautomation.data.remote.AuthExpiredException) {
            st.authExpired = true
            qDao.setStatusError(item.id, item.status, item.retryCount, SyncErrorKind.AUTH_EXPIRED.name, err.message)
            return true
        }
        val isMissingTab = err is com.financeautomation.data.remote.SheetNotFoundException ||
            err.message?.contains("unable to parse range", ignoreCase = true) == true
        val stopRun: Boolean
        if (isTransportOrServerError(err) || isMissingTab) {
            st.transportFailure = true
            st.failedIds.add(item.transactionId)
            if (txn != null) markTransportFailure(item, txn, err) else handleItemTransportFailure(item, err)
            stopRun = isRunWideFailure(err)
        } else {
            markPermanentFailure(item, err)
            stopRun = false
        }
        if (item.operationType == SyncQueueEntity.OP_VOID &&
            qDao.getById(item.id)?.status == SyncQueueEntity.STATUS_FAILED
        ) {
            val req = try {
                AccountingRequestJsonAdapter.voidExpenseRequestFromJson(item.payloadJson)
            } catch (e: Exception) { null }
            if (req != null) {
                // Until a retry succeeds the sheet still shows the entry, so this device shows it too
                val res = restoreBeforeVoid(item.transactionId, req)
                if (res is Result.Error) {
                    val restoreMsg = res.exception.message ?: res.exception.javaClass.simpleName
                    Diagnostics.record("VoidRestore", "Failed to restore local entry before void: ${com.financeautomation.core.utils.PrivacyScrubber.scrub(restoreMsg)}")
                    val updatedReq = req.copy(restorePending = true, hasRestorePendingField = true)
                    qDao.updatePayloadJson(item.id, AccountingRequestJsonAdapter.voidExpenseRequestToJson(updatedReq))
                } else {
                    val updatedReq = req.copy(restorePending = false, hasRestorePendingField = true)
                    qDao.updatePayloadJson(item.id, AccountingRequestJsonAdapter.voidExpenseRequestToJson(updatedReq))
                }
            }
        }
        return stopRun
    }

    /**
     * A permanent failure is shown as a failed queue item with its reason. The transaction keeps its review state, so a
     * row the user already confirmed does not come back to Needs Review.
     */
    private suspend fun markPermanentFailure(item: SyncQueueEntity, err: Throwable?, fallbackDetail: String? = null) {
        val kind = SyncErrorKind.fromThrowable(err).name
        val detail = err?.message ?: fallbackDetail ?: err?.javaClass?.simpleName ?: "Permanent failure"
        resolveSyncQueueDao().setStatusError(item.id, SyncQueueEntity.STATUS_FAILED, 999, kind, com.financeautomation.core.utils.PrivacyScrubber.scrub(detail))
    }

    private fun isRunWideFailure(err: Throwable): Boolean = when (err) {
        is java.net.SocketTimeoutException,
        is java.net.UnknownHostException,
        is java.net.ConnectException,
        is java.net.NoRouteToHostException -> true
        is com.financeautomation.data.remote.GoogleSheetsApiException -> err.isRunWideBackoff()
        is GoogleDriveApiException -> err.isRetryable()
        else -> false
    }

    private suspend fun handleItemTransportFailure(item: SyncQueueEntity, throwable: Throwable? = null) {
        val qDao = resolveSyncQueueDao()
        val isTransient = isTransientNetworkFailure(throwable) || isRateLimit(throwable)
        val newRetries = if (isTransient) item.retryCount else item.retryCount + 1
        val kind = SyncErrorKind.fromThrowable(throwable).name
        val detail = com.financeautomation.core.utils.PrivacyScrubber.scrub(throwable?.message ?: throwable?.javaClass?.simpleName ?: "Transport failure")
        if (newRetries >= MAX_SYNC_RETRIES) {
            qDao.setStatusError(item.id, SyncQueueEntity.STATUS_FAILED, newRetries, kind, detail)
        } else {
            qDao.setStatusError(item.id, SyncQueueEntity.STATUS_PENDING, newRetries, kind, detail)
        }
    }

    /**
     * Where a carried copy dated before this year really is, as workbook id and tab. A copy keeps the original date,
     * so after a year turns the year of its date can name the wrong workbook. Null for any other row, and when no
     * workbook holds it. Reads only for such a copy; no workbook is created.
     */
    private suspend fun locateCarriedCopy(txn: Transaction): Result<Pair<String, String>?> {
        val isCopy = txn.merchant.removePrefix("[Void] ").startsWith("[Carried from", ignoreCase = true)
        val rowYear = Instant.ofEpochMilli(txn.timestamp).atZone(sheetTimeZone).year
        val currentYear = Instant.ofEpochMilli(clock()).atZone(sheetTimeZone).year
        val sheets = googleSheetsClient
        if (!isCopy || rowYear >= currentYear || sheets == null) return Result.Success(null)
        for (year in currentYear downTo rowYear) {
            var id = preferencesRepository?.getSpreadsheetIdForYearSync(year)
            if (id.isNullOrBlank()) {
                val found = workbookResolver?.findExisting(year)
                if (found is Result.Error) return Result.Error(found.exception)
                id = (found as? Result.Success)?.data
            }
            if (id.isNullOrBlank()) continue
            val snapshot = sheets.readLedgerSnapshot(id)
            if (snapshot is Result.Error) return Result.Error(snapshot.exception)
            val tab = (snapshot as Result.Success).data.monthTabs.firstOrNull { month ->
                month.debits.any { it.uuid.equals(txn.id, ignoreCase = true) }
            }?.tabName
            if (tab != null) return Result.Success(id to tab)
        }
        return Result.Success(null)
    }

    private suspend fun savedRowCells(current: Transaction): List<Any?> {
        val stored = resolveTransactionDao().getById(current.id)?.status ?: current.status.value
        val (txn, status) = beforeWaitingVoid(current, stored, waitingVoids()[current.id]?.second?.prior)
        val safeNote = if (txn.note.trimStart().startsWith("=")) "'${txn.note}" else txn.note
        return listOf(
            txn.dateSerial ?: DateSerialUtils.toDateSerial(txn.timestamp),
            txn.timeSerial ?: DateSerialUtils.toTimeSerial(txn.timestamp),
            txn.account,
            txn.merchant,
            txn.tripTag,
            txn.category,
            txn.totalAmount,
            txn.companions,
            txn.myShare,
            txn.owedToMe,
            status,
            safeNote
        )
    }

    /**
     * Copies the rows waiting to be restored in groups, one read and one write for each workbook. Returns the queue
     * ids it finished and whether the run has to stop. Anything it cannot place is left for the loop that sends one
     * entry at a time, which also records each failure.
     */
    private suspend fun deliverRestoreRows(
        pending: List<SyncQueueEntity>,
        st: RunState,
        deliveredMonths: MutableSet<java.time.YearMonth>
    ): Pair<Set<Long>, Boolean> {
        val sheets = googleSheetsClient ?: return emptySet<Long>() to false
        val restores = pending.filter { item ->
            item.planJson == null && (
                item.operationType == SyncQueueEntity.OP_RESTORE_INFLOW ||
                    item.operationType == SyncQueueEntity.OP_RESTORE_PAYABLE ||
                    (item.operationType == SyncQueueEntity.OP_INSERT && item.payloadJson.startsWith(RESTORE_ROW_PREFIX))
                )
        }
        if (restores.size < MIN_ROWS_TO_GROUP) return emptySet<Long>() to false

        val queue = resolveSyncQueueDao()
        val transactions = resolveTransactionDao()
        val byYear = mutableMapOf<Int, MutableList<RestoreRow>>()
        for (item in restores) {
            val (year, row) = restoreRowFor(item) ?: continue
            byYear.getOrPut(year) { mutableListOf() }.add(row)
        }

        val done = mutableSetOf<Long>()
        for ((year, rows) in byYear) {
            val spreadsheetId = if (workbookResolver != null) {
                (workbookResolver.resolveForYear(year) as? Result.Success)?.data
            } else {
                preferencesRepository?.getSpreadsheetIdForYearSync(year)
            }
            if (spreadsheetId.isNullOrBlank()) continue
            when (val written = RestoreRowBatch(sheets).write(spreadsheetId, rows)) {
                is Result.Success -> for (row in rows) {
                    val at = written.data[row.queueId] ?: continue
                    val item = restores.first { it.id == row.queueId }
                    if (item.operationType == SyncQueueEntity.OP_INSERT) {
                        val entity = transactions.getById(item.transactionId)
                        if (entity != null) {
                            transactions.updateSyncState(entity.id, deliveredState(entity), at)
                            deliveredMonths.add(
                                java.time.YearMonth.from(Instant.ofEpochMilli(entity.timestamp).atZone(sheetTimeZone))
                            )
                        }
                    }
                    queue.deleteById(item.id)
                    done.add(item.id)
                }
                is Result.Error -> {
                    val error = written.exception
                    Diagnostics.record("WorkbookRecovery", "GROUPED_RESTORE_FAILED: ${error.javaClass.simpleName}")
                    if (error is com.financeautomation.data.remote.AuthExpiredException || isTransportOrServerError(error)) {
                        val first = restores.first { it.id == rows.first().queueId }
                        val txn = if (first.operationType == SyncQueueEntity.OP_INSERT) {
                            transactions.getById(first.transactionId)?.toDomain()
                        } else {
                            null
                        }
                        if (failItem(first, txn, error, st)) return done to true
                    }
                }
                is Result.Loading -> {}
            }
        }
        return done to false
    }

    /** The workbook year and the row for one queued restore, or null when the single path has to handle it. */
    private suspend fun restoreRowFor(item: SyncQueueEntity): Pair<Int, RestoreRow>? {
        if (item.operationType == SyncQueueEntity.OP_INSERT) {
            val txn = resolveTransactionDao().getById(item.transactionId)?.toDomain() ?: return null
            val home = parseMonthTab(item.payloadJson.substringAfterLast(RESTORE_TAB_MARK, ""))
                ?: com.financeautomation.domain.usecase.CarriedCopies.homeMonth(txn.merchant)
            val year = home?.year ?: Instant.ofEpochMilli(txn.timestamp).atZone(sheetTimeZone).year
            val tab = home?.format(DateTimeFormatter.ofPattern("MMMyy", Locale.US)) ?: formatMonthTabName(txn.timestamp)
            return year to RestoreRow(
                item.id, tab, com.financeautomation.domain.model.TableType.DEBIT, txn.id, savedRowCells(txn)
            )
        }
        if (item.operationType == SyncQueueEntity.OP_RESTORE_INFLOW) {
            val inflow = resolveInflowDao()?.getById(item.transactionId) ?: return null
            val at = AccountingRequestJsonAdapter.restoreInflowRequestFromJson(item.payloadJson).timestamp
            val year = Instant.ofEpochMilli(at).atZone(sheetTimeZone).year
            return year to RestoreRow(
                item.id, formatMonthTabName(at), com.financeautomation.domain.model.TableType.INFLOW, inflow.id,
                com.financeautomation.data.remote.restoreInflowCells(inflow, hasSettledDebts(inflow.id))
            )
        }
        val debt = debtBeforeWaitingVoid(item.transactionId) ?: return null
        val request = AccountingRequestJsonAdapter.restorePayableRequestFromJson(item.payloadJson)
        return request.year to RestoreRow(
            item.id, request.tabName, com.financeautomation.domain.model.TableType.PAYABLE, debt.uuid,
            com.financeautomation.data.remote.restorePayableCells(debt)
        )
    }

    /**
     * The row of an expense that was already on a sheet, written exactly as the phone holds it. Nothing is split or
     * netted again: that would reopen a debt that has since been settled or carried.
     */
    private suspend fun savedRowPlan(txn: Transaction, tabName: String): AccountingPlan {
        val cells = savedRowCells(txn)
        return AccountingPlan(
            appends = listOf(
                com.financeautomation.domain.model.NewRow(
                    table = com.financeautomation.domain.model.TableType.DEBIT,
                    tab = tabName,
                    uuid = txn.id,
                    cells = cells
                )
            ),
            message = "Row restored"
        )
    }

    /** Voids waiting to be sent that record how the entry was before, by transaction id. */
    private suspend fun waitingVoids(): Map<String, Pair<SyncQueueEntity, com.financeautomation.domain.model.VoidExpenseRequest>> =
        resolveSyncQueueDao().getAllQueueFlow().first()
            .filter { it.operationType == SyncQueueEntity.OP_VOID && it.status == SyncQueueEntity.STATUS_PENDING }
            .mapNotNull { item ->
                val req = AccountingRequestJsonAdapter.voidExpenseRequestFromJson(item.payloadJson)
                if (req.prior == null) null else item.transactionId to (item to req)
            }
            .toMap()

    /** The entry as the new sheet should first hold it: as it was before a void that is still waiting. */
    private fun beforeWaitingVoid(
        txn: Transaction,
        storedStatus: String,
        prior: com.financeautomation.domain.model.VoidPriorState?
    ): Pair<Transaction, String> =
        if (prior == null) {
            txn to storedStatus
        } else {
            txn.copy(
                totalAmount = prior.totalAmount,
                myShare = prior.myShare,
                owedToMe = prior.owedToMe,
                merchant = prior.merchant
            ) to prior.status
        }

    /** A debt as the new sheet should first hold it: as it was before a void that is still waiting. */
    private suspend fun debtBeforeWaitingVoid(uuid: String): com.financeautomation.data.local.entity.PayableEntity? {
        val stored = resolvePayableDao()?.getByUuid(uuid) ?: return null
        val prior = waitingVoids().values.mapNotNull { it.second.prior }.firstOrNull { it.debtId == uuid } ?: return stored
        return stored.copy(
            amountIOwe = prior.debtAmount,
            repaymentStatus = prior.debtStatus,
            whatFor = prior.debtWhatFor
        )
    }

    private fun deliveredState(entity: TransactionEntity): String =
        if (entity.status.equals("Void", ignoreCase = true)) SyncState.VOID.name else SyncState.SYNCED.name

    /** The first day of the month a tab such as "Dec26" holds, or null for any other text. */
    private fun parseMonthTab(tab: String): java.time.LocalDate? =
        if (!MONTH_TAB_PATTERN.matches(tab)) {
            null
        } else {
            com.financeautomation.domain.usecase.CarriedCopies.homeMonth("[Carried from $tab]")?.minusMonths(1)
        }

    private fun formatMonthTabName(timestamp: Long): String {
        val dateTime = Instant.ofEpochMilli(timestamp).atZone(sheetTimeZone)
        val formatter = DateTimeFormatter.ofPattern("MMMyy", Locale.US)
        return dateTime.format(formatter)
    }

    companion object {
        private val THREE_LETTER_TWO_DIGIT_PATTERN = Regex("^[A-Za-z]{3}\\d{2}\$")
        private val MONTH_TAB_PATTERN = Regex("^(Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Oct|Nov|Dec)[0-9]{2}$", RegexOption.IGNORE_CASE)
        const val SQLITE_IN_CHUNK = 500
        /** From this many waiting restores on, they are copied in groups. */
        const val MIN_ROWS_TO_GROUP = 2
        /** Marks a queued expense that is copied to a new sheet exactly as saved, followed by its id. */
        const val RESTORE_ROW_PREFIX = "restore:"
        /** Separates the id from the tab the row had in the replaced workbook. */
        const val RESTORE_TAB_MARK = "|tab:"
        /** A bulk removal of more than this many rows (and over half the synced rows) is held back. */
        const val PRUNE_BRAKE_MIN_ROWS = 20
        const val MAX_SYNC_RETRIES: Int = 8
        private const val RECONCILE_KEY = "reconcile"
        private const val CHECK_ALL_MONTHS_KEY = "check_all_months"
        const val CHECK_ALL_MONTHS_COOLDOWN_MS = 10 * 60 * 1000L
        const val AMOUNT_MESSAGE: String = "Enter an amount greater than zero"

        private const val ORIGINAL_ERROR_PREFIX = " [Original: "
        private const val ORIGINAL_ERROR_SUFFIX = "]"

        fun formatRestorePendingError(restoreErrorMessage: String, originalDetail: String): String {
            val cleanOriginal = extractOriginalDetail(originalDetail)
            if (cleanOriginal.isBlank()) return "Could not restore from sheet: $restoreErrorMessage"
            val prefix = "Could not restore from sheet: "
            val suffix = "$ORIGINAL_ERROR_PREFIX$cleanOriginal$ORIGINAL_ERROR_SUFFIX"
            val maxRestoreLen = com.financeautomation.core.utils.PrivacyScrubber.MAX_LENGTH - prefix.length - suffix.length
            val trimmedRestore = if (maxRestoreLen > 0 && restoreErrorMessage.length > maxRestoreLen) {
                restoreErrorMessage.take(maxRestoreLen)
            } else if (maxRestoreLen <= 0) {
                "failed"
            } else {
                restoreErrorMessage
            }
            val combined = "$prefix$trimmedRestore$suffix"
            return if (combined.length > com.financeautomation.core.utils.PrivacyScrubber.MAX_LENGTH) {
                val availOrig = (com.financeautomation.core.utils.PrivacyScrubber.MAX_LENGTH - prefix.length - "failed$ORIGINAL_ERROR_PREFIX$ORIGINAL_ERROR_SUFFIX".length).coerceAtLeast(10)
                "$prefix" + "failed$ORIGINAL_ERROR_PREFIX${cleanOriginal.take(availOrig)}$ORIGINAL_ERROR_SUFFIX"
            } else {
                combined
            }
        }

        fun extractOriginalDetail(detail: String?): String {
            if (detail == null) return ""
            if (detail.contains(ORIGINAL_ERROR_PREFIX) && detail.endsWith(ORIGINAL_ERROR_SUFFIX)) {
                return detail.substringAfter(ORIGINAL_ERROR_PREFIX).substringBeforeLast(ORIGINAL_ERROR_SUFFIX)
            }
            if (detail.startsWith("Could not restore from sheet")) {
                return ""
            }
            return detail
        }

        fun isRestorePending(item: SyncQueueEntity): Boolean {
            if (item.operationType != SyncQueueEntity.OP_VOID || item.status != SyncQueueEntity.STATUS_FAILED) {
                return false
            }
            return try {
                val req = AccountingRequestJsonAdapter.voidExpenseRequestFromJson(item.payloadJson)
                if (req.hasRestorePendingField) {
                    req.restorePending
                } else {
                    item.lastErrorDetail?.startsWith("Could not restore from sheet") == true
                }
            } catch (_: Exception) {
                false
            }
        }
    }
}
