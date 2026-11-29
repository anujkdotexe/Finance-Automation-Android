package com.financeautomation.data.remote

import com.financeautomation.core.constants.SheetSchemaConstants
import com.financeautomation.core.model.Result
import com.financeautomation.core.utils.DateSerialUtils
import com.financeautomation.core.utils.Diagnostics
import com.financeautomation.data.local.dao.InflowDao
import com.financeautomation.data.local.dao.LineageDao
import com.financeautomation.data.local.dao.PayableDao
import com.financeautomation.data.local.dao.SyncQueueDao
import com.financeautomation.data.local.dao.getByTabAndSheetRowIndex
import com.financeautomation.data.local.dao.TransactionDao
import com.financeautomation.data.local.entity.LineageEntity
import com.financeautomation.data.local.entity.SyncQueueEntity
import java.time.Instant
import com.financeautomation.domain.model.AccountingPlan
import com.financeautomation.domain.model.CarryForwardRequest
import com.financeautomation.domain.model.CellEdit
import com.financeautomation.domain.model.LedgerDebit
import com.financeautomation.domain.model.LedgerPayable
import com.financeautomation.domain.model.LogCreditRequest
import com.financeautomation.domain.model.LogPayableRequest
import com.financeautomation.domain.model.LogRepaymentRequest
import com.financeautomation.domain.model.NewRow
import com.financeautomation.domain.model.TableType
import com.financeautomation.domain.model.YearCloseRequest
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import com.financeautomation.domain.usecase.CarryForwardUseCase
import com.financeautomation.domain.usecase.CarriedDebtChain
import com.financeautomation.domain.usecase.CarriedResolution
import com.financeautomation.domain.usecase.NettingUseCase
import com.financeautomation.domain.usecase.RepaymentWaterfallUseCase
import com.financeautomation.domain.usecase.SettlementWaterfallUseCase
import com.financeautomation.domain.usecase.ChainRow
import com.financeautomation.domain.usecase.StoredPlanReplay
import com.financeautomation.domain.usecase.VoidTransactionUseCase
import com.financeautomation.domain.usecase.YearCloseUseCase
import com.financeautomation.domain.utils.AccountingUtils
import com.financeautomation.domain.utils.Tolerances
import java.util.Locale
import java.util.UUID

private val MONTH_TAB_REGEX = Regex("""^(Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Oct|Nov|Dec)(\d{2})$""", RegexOption.IGNORE_CASE)
private val ROW_REF_REGEX = Regex("""^(?:'([^']+)'|([^'!]+))!(?:Row)?(\d+)(?:\s*[\[\(]([^\]\)]+)[\]\)])?$""", RegexOption.IGNORE_CASE)

data class PayableOutcome(
    val netAmount: Double,
    val fullyRepaid: Boolean,
    val dateSerial: Int?
)

private sealed interface WorkbookReplayAction {
    data object SkipAlreadyWritten : WorkbookReplayAction
    data class Send(val plan: AccountingPlan, val movedFrom: List<ChainRow>) : WorkbookReplayAction
}

/**
 * Handles two-phase durable execution of complex accounting operations in the sync queue:
 * Friend settlements (OP_LOG_CREDIT), payables (OP_LOG_PAYABLE), repayments (OP_LOG_REPAYMENT),
 * monthly rollover (OP_CARRY_FORWARD), and annual closing (OP_YEAR_CLOSE).
 */
open class AccountingSyncExecutor(
    private val googleSheetsClient: GoogleSheetsClient,
    private val googleDriveClient: GoogleDriveClient,
    private val syncQueueDao: SyncQueueDao? = null,
    private val lineageDao: LineageDao? = null,
    private val transactionDao: TransactionDao? = null,
    private val inflowDao: InflowDao? = null,
    private val payableDao: PayableDao? = null,
    private val syncQueueDaoProvider: (suspend () -> SyncQueueDao)? = null,
    private val lineageDaoProvider: (suspend () -> LineageDao)? = null,
    private val transactionDaoProvider: (suspend () -> TransactionDao)? = null,
    private val inflowDaoProvider: (suspend () -> InflowDao)? = null,
    private val payableDaoProvider: (suspend () -> PayableDao)? = null,
    private val accountsProvider: (suspend () -> List<String>)? = null,
    private val categoriesProvider: (suspend () -> List<String>)? = null,
    private val settlementWaterfallUseCase: SettlementWaterfallUseCase = SettlementWaterfallUseCase(),
    private val repaymentWaterfallUseCase: RepaymentWaterfallUseCase = RepaymentWaterfallUseCase(),
    private val carryForwardUseCase: CarryForwardUseCase = CarryForwardUseCase(),
    private val nettingUseCase: NettingUseCase = NettingUseCase(),
    private val yearCloseUseCase: YearCloseUseCase = YearCloseUseCase(),
    private val voidTransactionUseCase: VoidTransactionUseCase = VoidTransactionUseCase(),
    private val previousWorkbookIdProvider: (suspend (year: Int) -> String?)? = null,
    private val nextWorkbookIdProvider: (suspend (year: Int) -> String?)? = null,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    constructor(
        googleSheetsClient: GoogleSheetsClient,
        googleDriveClient: GoogleDriveClient,
        syncQueueDao: SyncQueueDao,
        lineageDao: LineageDao,
        settlementWaterfallUseCase: SettlementWaterfallUseCase = SettlementWaterfallUseCase(),
        repaymentWaterfallUseCase: RepaymentWaterfallUseCase = RepaymentWaterfallUseCase(),
        carryForwardUseCase: CarryForwardUseCase = CarryForwardUseCase(),
        nettingUseCase: NettingUseCase = NettingUseCase(),
        yearCloseUseCase: YearCloseUseCase = YearCloseUseCase(),
        previousWorkbookIdProvider: (suspend (year: Int) -> String?)? = null,
        nextWorkbookIdProvider: (suspend (year: Int) -> String?)? = null
    ) : this(
        googleSheetsClient = googleSheetsClient,
        googleDriveClient = googleDriveClient,
        syncQueueDao = syncQueueDao,
        lineageDao = lineageDao,
        transactionDao = null,
        inflowDao = null,
        payableDao = null,
        syncQueueDaoProvider = null,
        lineageDaoProvider = null,
        transactionDaoProvider = null,
        inflowDaoProvider = null,
        payableDaoProvider = null,
        accountsProvider = null,
        categoriesProvider = null,
        settlementWaterfallUseCase = settlementWaterfallUseCase,
        repaymentWaterfallUseCase = repaymentWaterfallUseCase,
        carryForwardUseCase = carryForwardUseCase,
        nettingUseCase = nettingUseCase,
        yearCloseUseCase = yearCloseUseCase,
        previousWorkbookIdProvider = previousWorkbookIdProvider,
        nextWorkbookIdProvider = nextWorkbookIdProvider
    )

    private suspend fun resolveSyncQueueDao(): SyncQueueDao =
        syncQueueDao ?: syncQueueDaoProvider?.invoke()
            ?: throw IllegalStateException("SyncQueueDao or provider must be supplied")

    private suspend fun resolveLineageDao(): LineageDao =
        lineageDao ?: lineageDaoProvider?.invoke()
            ?: throw IllegalStateException("LineageDao or provider must be supplied")

    private suspend fun resolveTransactionDao(): TransactionDao? =
        transactionDao ?: transactionDaoProvider?.invoke()

    private suspend fun resolveInflowDao(): InflowDao? =
        inflowDao ?: inflowDaoProvider?.invoke()

    private suspend fun resolvePayableDao(): PayableDao? =
        payableDao ?: payableDaoProvider?.invoke()

    suspend fun executeLogCredit(
        item: SyncQueueEntity,
        spreadsheetId: String,
        tabName: String
    ): Result<Unit> {
        val req = AccountingRequestJsonAdapter.creditRequestFromJson(item.payloadJson)
        val saved = item.planJson?.let { AccountingPlanJsonAdapter.fromJson(it) }
            ?.takeUnless { it.edits.isEmpty() && it.appends.isEmpty() }
        if (saved != null) return replayStoredPlan(item.id, spreadsheetId, saved, reqTimestamp = req.timestamp)

        val dateSerial = DateSerialUtils.toDateSerial(req.timestamp)
        val timeSerial = DateSerialUtils.toTimeSerial(req.timestamp)

        val snapRes = googleSheetsClient.readLedgerSnapshot(spreadsheetId)
        if (snapRes is Result.Error) {
            return Result.Error(snapRes.exception)
        }
        val snapshot = (snapRes as Result.Success).data
        if (!snapshot.isComplete) {
            return Result.Error(java.io.IOException("The sheet read was incomplete"))
        }
        val allDebits = mapDebitsFromSnapshot(snapshot)

        var nextSnapshot: LedgerWorkbookSnapshot? = null
        var movedOriginals = emptyList<ChainRow>()
        val next = creditInNextWorkbook(req, dateSerial, timeSerial, allDebits, snapshot.monthTabs, tabName, spreadsheetId)
        if (next is Result.Error) return Result.Error(next.exception)
        val nextResult = (next as Result.Success).data

        val plan: AccountingPlan
        if (nextResult != null) {
            plan = nextResult.first.withInflowUuid(item.transactionId)
            nextSnapshot = nextResult.second
            movedOriginals = nextResult.third
        } else {
            plan = planCredit(req, tabName, allDebits, dateSerial, timeSerial)
                .withInflowUuid(item.transactionId)
                .copy(sourceWorkbookId = spreadsheetId)
        }

        val planJson = AccountingPlanJsonAdapter.toJson(plan)
        resolveSyncQueueDao().updatePlanJson(item.id, planJson)

        val applied = applyAccountingPlan(spreadsheetId, plan, nextSpreadsheetId = plan.workbookId)
        if (applied is Result.Success && nextSnapshot != null) {
            alignLocalAfterReplay(
                snapshot.copy(monthTabs = snapshot.monthTabs + nextSnapshot.monthTabs),
                plan,
                movedOriginals
            )
        }
        return applied
    }

    private suspend fun planCredit(
        req: LogCreditRequest,
        tabName: String,
        debits: List<LedgerDebit>,
        dateSerial: Int,
        timeSerial: Double
    ): AccountingPlan {
        val lineageRecords = resolveLineageDao().getAll().map { it.toDomain() }
        val resolveCarriedFn: (LedgerDebit) -> LedgerDebit? = { carriedRow ->
            carryForwardUseCase.resolveCarriedDebit(carriedRow, debits, lineageRecords)
        }
        return settlementWaterfallUseCase(
            settler = req.settler,
            amount = req.amount,
            explicitRefs = req.explicitRefs,
            creditDateSerial = dateSerial,
            creditTimeSerial = timeSerial,
            account = req.account,
            inflowType = req.inflowType,
            reason = req.reason,
            tabName = tabName,
            allDebits = debits,
            resolveCarriedFn = resolveCarriedFn
        ).let { StoredPlanReplay.withExpectedValues(it, debits, emptyList()) }
    }

    internal fun matchesExplicitRef(explicitRefs: List<String>, debit: LedgerDebit): Boolean {
        if (explicitRefs.isEmpty()) return false
        val debitUuid = debit.uuid?.trim().orEmpty()
        val tabRowRef = "${debit.tab}!Row${debit.row}".lowercase()
        val quotedTabRowRef = "'${debit.tab}'!Row${debit.row}".lowercase()
        for (ref in explicitRefs) {
            val trimmed = ref.trim()
            if (trimmed.isEmpty()) continue
            if (debitUuid.isNotEmpty() && trimmed.equals(debitUuid, ignoreCase = true)) return true
            val match = ROW_REF_REGEX.matchEntire(trimmed)
            if (match != null) {
                val embeddedUuid = match.groupValues.getOrNull(4)?.trim().orEmpty()
                if (embeddedUuid.isNotEmpty()) {
                    if (debitUuid.isNotEmpty()) {
                        if (embeddedUuid.equals(debitUuid, ignoreCase = true)) return true
                        // When the reference carries an id and the debit has a different non-blank id,
                        // do not fall through to match by tab and row.
                        continue
                    }
                }
                val tabName = (match.groupValues.getOrNull(1)?.takeIf { it.isNotBlank() } ?: match.groupValues.getOrNull(2) ?: "").trim()
                val rowNum = match.groupValues.getOrNull(3)?.toIntOrNull() ?: 0
                if (debit.tab.equals(tabName, ignoreCase = true) && debit.row == rowNum) {
                    return true
                }
            } else {
                val lower = trimmed.lowercase()
                if (lower == tabRowRef || lower == quotedTabRowRef) return true
            }
        }
        return false
    }

    /**
     * A settlement from a friend dated last year can arrive after the year carry moved their debt to the next workbook.
     * Both workbooks are searched before planning. Only debts carried over from before the payment count there:
     * CarriedDebtChain proves the carried copy, so an untouched copy is paid and new debts are never touched.
     * Success with null means there is no such debt; an error means it could not be looked up or read, and the entry is retried.
     */
    private suspend fun creditInNextWorkbook(
        req: LogCreditRequest,
        paidSerial: Int,
        timeSerial: Double,
        currentDebits: List<LedgerDebit>,
        currentTabs: List<MonthTabSnapshot>,
        currentTabName: String,
        currentSpreadsheetId: String
    ): Result<Triple<AccountingPlan, LedgerWorkbookSnapshot, List<ChainRow>>?> {
        val hasCarriedDebt = currentDebits.any { d ->
            d.status.equals("Carried Fwd", ignoreCase = true) &&
                (matchesExplicitRef(req.explicitRefs, d) ||
                    (req.settler.isNotBlank() && AccountingUtils.tokens(d.companions).any { AccountingUtils.eq(it, req.settler) }))
        }
        val nextYear = DateSerialUtils.fromDateSerial(paidSerial).year + 1
        val nextYearStarted = java.time.Instant.ofEpochMilli(clock()).atZone(java.time.ZoneId.of("Asia/Kolkata")).year >= nextYear
        if (!hasCarriedDebt && !nextYearStarted) {
            return Result.Success(null)
        }

        val provider = nextWorkbookIdProvider ?: return Result.Success(null)

        val workbookId = try {
            provider(nextYear)
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            return Result.Error(e)
        }
        if (workbookId.isNullOrBlank()) return Result.Success(null)

        val read = googleSheetsClient.readLedgerSnapshot(workbookId)
        if (read is Result.Error) return Result.Error(read.exception)
        val snapshot = (read as Result.Success).data
        if (!snapshot.isComplete) {
            return Result.Error(java.io.IOException("The next year's sheet read was incomplete"))
        }

        val currentChainRows = currentTabs.flatMap { m -> m.debits.map { it.toChainRow(m.tabName) } }
        val nextChainRows = snapshot.monthTabs.flatMap { m -> m.debits.map { it.toChainRow(m.tabName) } }
        val allChainRows = currentChainRows + nextChainRows

        val nextDebits = mapDebitsFromSnapshot(snapshot)
        val provenCopies = mutableListOf<LedgerDebit>()
        val movedOriginals = mutableListOf<ChainRow>()

        // Debits carried forward in the current workbook that match the settler or explicit refs
        val candidateOriginals = currentDebits.filter { d ->
            d.status.equals("Carried Fwd", ignoreCase = true) &&
                (matchesExplicitRef(req.explicitRefs, d) ||
                    (req.settler.isNotBlank() && AccountingUtils.tokens(d.companions).any { AccountingUtils.eq(it, req.settler) }))
        }

        for (original in candidateOriginals) {
            val originalRow = original.toChainRow(original.tab)
            val res = CarriedDebtChain.resolve(originalRow, allChainRows, original.owed)
            if (res is CarriedResolution.Untouched) {
                val live = res.copies.last()
                val liveDebit = nextDebits.firstOrNull { it.tab.equals(live.tab, ignoreCase = true) && it.row == live.row }
                if (liveDebit != null && (liveDebit.dateSerial ?: 0) <= paidSerial) {
                    provenCopies.add(liveDebit)
                    movedOriginals.add(originalRow)
                    movedOriginals.addAll(res.copies.dropLast(1))
                }
            }
        }

        if (provenCopies.isEmpty()) return Result.Success(null)

        // Find open old year debts (not carried) matching settler or explicit refs
        val openOldDebits = currentDebits.filter { d ->
            (d.status.equals("Pending", ignoreCase = true) || d.status.equals("Partial", ignoreCase = true)) &&
                d.owed > 0.0 &&
                (matchesExplicitRef(req.explicitRefs, d) ||
                    (req.settler.isNotBlank() && AccountingUtils.tokens(d.companions).any { AccountingUtils.eq(it, req.settler) }))
        }

        // Plan ONCE over open old year debts plus proven carried copies, oldest first (RepaymentOrder)
        val allCandidateDebits = (openOldDebits + provenCopies).distinctBy { "${it.tab}!Row${it.row}" }
            .sortedWith(com.financeautomation.domain.usecase.RepaymentOrder.debits)

        val mappedRefs = req.explicitRefs.map { ref ->
            val orig = candidateOriginals.firstOrNull { matchesExplicitRef(listOf(ref), it) }
            if (orig != null) {
                val res = CarriedDebtChain.resolve(orig.toChainRow(orig.tab), allChainRows, orig.owed)
                if (res is CarriedResolution.Untouched) {
                    val live = res.copies.last()
                    "'${live.tab}'!Row${live.row}"
                } else ref
            } else ref
        }

        // The income row stays in the workbook and month tab of its own date (currentTabName)
        val plan = planCredit(
            req = req.copy(explicitRefs = mappedRefs),
            tabName = currentTabName,
            debits = allCandidateDebits,
            dateSerial = paidSerial,
            timeSerial = timeSerial
        )
        if (plan.edits.isEmpty() && plan.appends.isEmpty()) return Result.Success(null)
        return Result.Success(
            Triple(
                plan.copy(
                    workbookId = workbookId,
                    sourceWorkbookId = currentSpreadsheetId,
                    nextWorkbookId = workbookId,
                    nextYear = nextYear
                ),
                snapshot,
                movedOriginals
            )
        )
    }

    /**
     * The use case generates a random id for the Table 2 row. Store the credit request id instead, so the row can be
     * found again later (for example to void it). Plans cached before this change keep their random id.
     */
    private fun AccountingPlan.withInflowUuid(inflowId: String): AccountingPlan = withInflowRowUuid(inflowId)

    /**
     * Voids the Table 2 row written for the given income entry, found by its id in column AD. Zeroes the amount and
     * prefixes the reason with "[Void] ", the same convention as a void debit. A row that is not found is an error
     * that is not retried (for example an entry written by an older build, which stored a different id).
     */
    suspend fun executeVoidInflow(
        item: SyncQueueEntity,
        spreadsheetId: String,
        tabName: String
    ): Result<Unit> {
        val req = AccountingRequestJsonAdapter.voidInflowRequestFromJson(item.payloadJson)
        var isV1 = false
        var targetTab = tabName
        // New layout id column first, then the older layout one (same order as the restore path)
        val rowRes = googleSheetsClient.findRowByUuid(spreadsheetId, tabName, SheetSchemaConstants.COL_LETTER_INFLOW_UUID, req.inflowId)
            .let { res ->
                if (res is Result.Success && res.data == null) {
                    val v1 = googleSheetsClient.findRowByUuid(spreadsheetId, tabName, SheetSchemaConstants.COL_LETTER_INFLOW_UUID_V1, req.inflowId)
                    if (v1 is Result.Success && v1.data != null) {
                        isV1 = true
                    }
                    v1
                } else res
            }
        if (rowRes is Result.Error) return Result.Error(rowRes.exception)
        var row = (rowRes as Result.Success).data

        if (row == null) {
            val tabsRes = googleSheetsClient.getSheetTabsWithIds(spreadsheetId)
            if (tabsRes is Result.Success) {
                for (other in tabsRes.data.keys.filter { it != tabName && MONTH_TAB_REGEX.matches(it) }) {
                    val r = googleSheetsClient.findRowByUuid(spreadsheetId, other, SheetSchemaConstants.COL_LETTER_INFLOW_UUID, req.inflowId)
                    if (r is Result.Success && r.data != null) {
                        targetTab = other
                        row = r.data
                        break
                    }
                    val rV1 = googleSheetsClient.findRowByUuid(spreadsheetId, other, SheetSchemaConstants.COL_LETTER_INFLOW_UUID_V1, req.inflowId)
                    if (rV1 is Result.Success && rV1.data != null) {
                        targetTab = other
                        row = rV1.data
                        isV1 = true
                        break
                    }
                }
            }
        }

        if (row == null) {
            if (req.deleteSheetRow) {
                resolveInflowDao()?.deleteById(req.inflowId)
                return Result.Success(Unit)
            }
            return Result.Error(IllegalStateException("Income row not found in $tabName for ${req.inflowId}"))
        }

        if (req.deleteSheetRow) {
            val inflowRange = if (isV1) "'$targetTab'!${SheetSchemaConstants.TABLE_2_INFLOWS_RANGE_V1.substringBefore(':')}$row:${SheetSchemaConstants.TABLE_2_INFLOWS_RANGE_V1.substringAfter(':')}$row"
                              else "'$targetTab'!${SheetSchemaConstants.COL_LETTER_INFLOW_DATE}$row:${SheetSchemaConstants.COL_LETTER_INFLOW_LINKED_DEBIT}$row"
            val idRange = if (isV1) "'$targetTab'!${SheetSchemaConstants.COL_LETTER_INFLOW_UUID_V1}$row"
                          else "'$targetTab'!${SheetSchemaConstants.COL_LETTER_INFLOW_UUID}$row"

            val clearRes = googleSheetsClient.batchClearValues(spreadsheetId, listOf(inflowRange, idRange))
            if (clearRes is Result.Error) return Result.Error(clearRes.exception)
            resolveInflowDao()?.deleteById(req.inflowId)
            return Result.Success(Unit)
        }

        val reasonRes = googleSheetsClient.getCellString(spreadsheetId, targetTab, "${SheetSchemaConstants.COL_LETTER_INFLOW_REASON}$row")
        if (reasonRes is Result.Error) return Result.Error(reasonRes.exception)
        val currentReason = (reasonRes as Result.Success).data.orEmpty()

        val plan = voidTransactionUseCase.voidInflow(targetTab, row, currentReason)
        val updates = plan.edits.associate { edit ->
            "'${edit.tab}'!${edit.column}${edit.row}" to listOf(listOf(edit.value))
        }
        return googleSheetsClient.batchUpdateValues(spreadsheetId, updates)
    }

    suspend fun executeLogPayable(
        item: SyncQueueEntity,
        spreadsheetId: String,
        tabName: String
    ): Result<PayableOutcome> {
        val plan: AccountingPlan
        val outcome: PayableOutcome
        if (item.planJson != null) {
            plan = AccountingPlanJsonAdapter.fromJson(item.planJson)
            val payAppend = plan.appends.find { it.table == TableType.PAYABLE }
            val netAmount = (payAppend?.cells?.getOrNull(4) as? Number)?.toDouble() ?: 0.0
            val fullyRepaid = (payAppend?.cells?.getOrNull(6) as? String)?.equals("Repaid", ignoreCase = true) == true
            val dateSerial = (payAppend?.cells?.getOrNull(0) as? Number)?.toInt()
            outcome = PayableOutcome(netAmount, fullyRepaid, dateSerial)
        } else {
            val req = AccountingRequestJsonAdapter.payableRequestFromJson(item.payloadJson)
            val dateSerial = DateSerialUtils.toDateSerial(req.timestamp)
            val timeSerial = DateSerialUtils.toTimeSerial(req.timestamp)

            val snapRes = googleSheetsClient.readLedgerSnapshot(spreadsheetId)
            if (snapRes is Result.Error) {
                return Result.Error(snapRes.exception)
            }
            val allDebits = mapDebitsFromSnapshot((snapRes as Result.Success).data)

            val nettingRes = nettingUseCase.nettingOnPayable(
                creditor = req.creditor,
                amount = req.amount,
                debits = allDebits,
                settleOneDebtFn = { row, paid, settler, allowFull ->
                    settlementWaterfallUseCase.settleOneDebt(row, paid, settler, allowFull)
                }
            )

            val newPayUuid = req.requestId
            val isFullyRepaid = nettingRes.netAmount <= 0.0
            val effectiveCategory = req.category.trim().ifBlank { com.financeautomation.core.constants.CategoryConstants.CATEGORY_OTHER }
            val effectiveWhatFor = com.financeautomation.core.utils.PayableFormatUtils.buildEffectiveWhatFor(req.whatFor, effectiveCategory)
            val payCells = listOf(
                dateSerial,
                timeSerial,
                req.creditor,
                effectiveWhatFor,
                AccountingUtils.round2(nettingRes.netAmount),
                if (isFullyRepaid) dateSerial else "",
                if (isFullyRepaid) "Repaid" else "Pending"
            )

            val newDebitUuid = req.transactionId ?: ("txn_" + UUID.randomUUID().toString().replace("-", "").take(12))
            val debitCells = listOf(
                dateSerial,
                timeSerial,
                "Other",
                if (req.whatFor.isNotBlank()) req.whatFor else "Paid by ${req.creditor}",
                "",
                effectiveCategory,
                AccountingUtils.round2(req.amount),
                "Personal",
                AccountingUtils.round2(req.amount),
                0.0,
                "Personal"
            )

            val appends = listOf(
                com.financeautomation.domain.model.NewRow(
                    table = TableType.DEBIT,
                    tab = tabName,
                    uuid = newDebitUuid,
                    cells = debitCells
                ),
                com.financeautomation.domain.model.NewRow(
                    table = TableType.PAYABLE,
                    tab = tabName,
                    uuid = newPayUuid,
                    cells = payCells
                )
            )

            plan = StoredPlanReplay.withExpectedValues(
                AccountingPlan(
                    edits = nettingRes.edits,
                    appends = appends,
                    excess = 0.0,
                    unmatched = false,
                    message = "Payable logged (₹${nettingRes.offsetTotal} offset against existing debits)"
                ),
                allDebits,
                emptyList()
            )

            val planJson = AccountingPlanJsonAdapter.toJson(plan)
            resolveSyncQueueDao().updatePlanJson(item.id, planJson)
            outcome = PayableOutcome(
                netAmount = AccountingUtils.round2(nettingRes.netAmount),
                fullyRepaid = isFullyRepaid,
                dateSerial = if (isFullyRepaid) dateSerial else null
            )
        }

        val applyResult = if (item.planJson != null) replayStoredPlan(item.id, spreadsheetId, plan)
        else applyAccountingPlan(spreadsheetId, plan)
        return when (applyResult) {
            is Result.Success -> Result.Success(outcome)
            is Result.Error -> Result.Error(applyResult.exception)
            is Result.Loading -> Result.Loading
        }
    }

    suspend fun executeLogRepayment(
        item: SyncQueueEntity,
        spreadsheetId: String,
        tabName: String
    ): Result<Unit> {
        val req = AccountingRequestJsonAdapter.repaymentRequestFromJson(item.payloadJson)
        // An older build could save a plan with nothing in it. Nothing of it was written, so it is planned again.
        val saved = item.planJson?.let { AccountingPlanJsonAdapter.fromJson(it) }
            ?.takeUnless { it.edits.isEmpty() && it.appends.isEmpty() }
        if (saved != null) return replayStoredPlan(item.id, spreadsheetId, saved, reqTimestamp = req.timestamp)

        val dateSerial = DateSerialUtils.toDateSerial(req.timestamp)

        val snapRes = googleSheetsClient.readLedgerSnapshot(spreadsheetId)
        if (snapRes is Result.Error) {
            return Result.Error(snapRes.exception)
        }
        val snapshot = (snapRes as Result.Success).data

        var plan = planRepayment(req, tabName, mapPayablesFromSnapshot(snapshot))
            .copy(sourceWorkbookId = spreadsheetId)
        var nextSnapshot: LedgerWorkbookSnapshot? = null
        var sourceSpreadsheetId: String? = null
        if (plan.edits.isEmpty() && plan.appends.isEmpty()) {
            val next = repaymentInNextWorkbook(req, dateSerial, spreadsheetId, tabName)
            if (next is Result.Error) return Result.Error(next.exception)
            val found = (next as Result.Success).data
                ?: return Result.Error(com.financeautomation.core.utils.NoOpenDebtException())
            plan = found.first
            nextSnapshot = found.second
        } else if (plan.excess > Tolerances.MONEY_LEFT) {
            val excessReq = req.copy(amount = plan.excess, explicitRef = null)
            val next = repaymentInNextWorkbook(excessReq, dateSerial, spreadsheetId, tabName)
            if (next is Result.Error) return Result.Error(next.exception)
            val found = (next as Result.Success).data
            if (found != null) {
                val (nextPlan, nextSnap) = found
                nextSnapshot = nextSnap
                val combinedEdits = plan.edits + nextPlan.edits
                val combinedAppends = nextPlan.appends
                plan = plan.copy(
                    edits = combinedEdits,
                    appends = combinedAppends,
                    excess = nextPlan.excess,
                    workbookId = nextPlan.workbookId,
                    sourceWorkbookId = spreadsheetId,
                    nextWorkbookId = nextPlan.nextWorkbookId,
                    nextYear = nextPlan.nextYear
                )
                sourceSpreadsheetId = spreadsheetId
            }
        }
        resolveSyncQueueDao().updatePlanJson(item.id, AccountingPlanJsonAdapter.toJson(plan))

        val applied = applyAccountingPlan(spreadsheetId, plan, nextSpreadsheetId = plan.workbookId)
        if (applied is Result.Success && nextSnapshot != null) {
            // The local debts of both workbooks follow: the old rows are carried and the copies now hold the debt
            alignLocalAfterReplay(
                snapshot.copy(monthTabs = snapshot.monthTabs + nextSnapshot.monthTabs), plan, emptyList()
            )
        }
        return applied
    }

    private suspend fun planRepayment(
        req: com.financeautomation.domain.model.LogRepaymentRequest,
        tabName: String,
        payables: List<LedgerPayable>
    ): AccountingPlan {
        val lineageRecords = resolveLineageDao().getAll().map { it.toDomain() }
        return repaymentWaterfallUseCase(
            creditor = req.creditor,
            amount = req.amount,
            explicitRef = req.explicitRef,
            dateSerial = DateSerialUtils.toDateSerial(req.timestamp),
            timeSerial = DateSerialUtils.toTimeSerial(req.timestamp),
            tabName = tabName,
            allPayables = payables,
            resolveCarriedFn = { carriedRow ->
                carryForwardUseCase.resolveCarriedPayable(carriedRow, payables, lineageRecords)
            },
            account = req.account,
            note = req.note
        ).let { StoredPlanReplay.withExpectedValues(it, emptyList(), payables) }
    }

    /**
     * A repayment dated last year can arrive after the new year's carry moved its debt to the next workbook. Only
     * debts carried over from before the payment count there: a carried copy keeps the date the money was first owed,
     * so a debt that is new in that year is never touched. Success with null means there is no such debt; an error
     * means it could not be looked up, and the entry is retried.
     */
    private suspend fun repaymentInNextWorkbook(
        req: com.financeautomation.domain.model.LogRepaymentRequest,
        paidSerial: Int,
        currentSpreadsheetId: String,
        paymentTab: String
    ): Result<Pair<AccountingPlan, LedgerWorkbookSnapshot>?> {
        val nextYear = DateSerialUtils.fromDateSerial(paidSerial).year + 1
        val provider = nextWorkbookIdProvider ?: return Result.Success(null)

        val workbookId = try {
            provider(nextYear)
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            return Result.Error(e)
        }
        if (workbookId.isNullOrBlank()) return Result.Success(null)

        val read = googleSheetsClient.readLedgerSnapshot(workbookId)
        if (read is Result.Error) return Result.Error(read.exception)
        val snapshot = (read as Result.Success).data
        if (!snapshot.isComplete) {
            return Result.Error(java.io.IOException("The next year's sheet read was incomplete"))
        }
        val carriedOver = mapPayablesFromSnapshot(snapshot).filter { row ->
            val owedSince = row.dateIncurredSerial
            row.whatFor.startsWith("[Carried from", ignoreCase = true) && owedSince != null && owedSince <= paidSerial
        }
        val hasOpenCarriedDebt = carriedOver.any { row ->
            (row.status == "Pending" || row.status == "Partial") &&
                AccountingUtils.tokens(row.paidBy).any { AccountingUtils.eq(it, req.creditor) }
        }
        if (!hasOpenCarriedDebt) return Result.Success(null)

        // Money left over after the debts was spent on the payment date, so its row stays in the payment's own
        // month and year. Only the debt edits go to the next year's workbook.
        val plan = planRepayment(req, paymentTab, carriedOver)
        if (plan.edits.isEmpty()) return Result.Success(null)
        return Result.Success(
            plan.copy(
                workbookId = workbookId,
                sourceWorkbookId = currentSpreadsheetId,
                nextWorkbookId = workbookId,
                nextYear = nextYear
            ) to snapshot
        )
    }

    /**
     * Sends a saved plan again, after checking it against the sheet. Whatever the earlier attempt reached, each
     * change is applied once: edits already there are not written again, edits of a debt that has since been carried
     * go to its live row, and when what was saved cannot be proven nothing is written at all. A row that says
     * "Carried Fwd" is never set open again. Appended rows are found by their ids and are never added twice.
     */
    suspend fun replayStoredPlan(
        itemId: Long,
        spreadsheetId: String,
        plan: AccountingPlan,
        reqTimestamp: Long? = null
    ): Result<Unit> {
        val sourceId = plan.sourceWorkbookId ?: spreadsheetId
        val nextId = plan.nextWorkbookId ?: if (plan.workbookId != null && plan.workbookId != spreadsheetId) plan.workbookId else null

        val effectiveNextYear: Int? = plan.nextYear ?: run {
            val ts = reqTimestamp ?: runCatching {
                val item = resolveSyncQueueDao().getById(itemId)
                item?.payloadJson?.let { json ->
                    val root = kotlinx.serialization.json.Json.parseToJsonElement(json).jsonObject
                    root["timestamp"]?.jsonPrimitive?.longOrNull
                }
            }.getOrNull()
            ts?.let {
                java.time.Instant.ofEpochMilli(it).atZone(java.time.ZoneId.of("Asia/Kolkata")).year + 1
            }
        }

        if (nextId != null && nextId != sourceId && effectiveNextYear == null) {
            return Result.Error(com.financeautomation.core.utils.UnprovableReplayException())
        }

        fun targetForTab(tab: String): Result<String> {
            return resolveWorkbookForTab(tab, sourceId, nextId, effectiveNextYear)
        }

        // Partition edits and appends by target workbook
        val distinctWbs = mutableListOf<String>()
        for (tab in plan.edits.map { it.tab } + plan.appends.map { it.tab }) {
            val wbRes = targetForTab(tab)
            if (wbRes is Result.Error) return Result.Error(wbRes.exception)
            val wb = (wbRes as Result.Success).data
            if (!distinctWbs.contains(wb)) distinctWbs.add(wb)
        }
        val targetId = distinctWbs.firstOrNull { it != sourceId } ?: sourceId
        if (distinctWbs.isEmpty()) distinctWbs.add(sourceId)

        // Read snapshots for all target workbooks
        val snapshots = mutableMapOf<String, LedgerWorkbookSnapshot>()
        for (wb in distinctWbs) {
            val sRes = googleSheetsClient.readLedgerSnapshot(wb)
            if (sRes is Result.Error) return Result.Error(sRes.exception)
            val sData = (sRes as Result.Success).data
            if (!sData.isComplete) {
                return Result.Error(java.io.IOException("The sheet read for $wb was incomplete; the saved entry was not sent"))
            }
            snapshots[wb] = sData
        }

        val actions = mutableMapOf<String, WorkbookReplayAction>()
        var updatedPlan = plan

        for (wb in distinctWbs) {
            val wbEdits = plan.edits.filter { (targetForTab(it.tab) as? Result.Success)?.data == wb }
            val wbAppends = plan.appends.filter { (targetForTab(it.tab) as? Result.Success)?.data == wb }
            if (wbEdits.isEmpty() && wbAppends.isEmpty()) {
                actions[wb] = WorkbookReplayAction.SkipAlreadyWritten
                continue
            }

            val snap = snapshots[wb]!!

            if (wbEdits.isEmpty()) {
                val allPresent = allAppendsOnSheet(wb, snap, wbAppends)
                if (allPresent is Result.Error) return Result.Error(allPresent.exception)
                if ((allPresent as Result.Success).data) {
                    actions[wb] = WorkbookReplayAction.SkipAlreadyWritten
                } else {
                    val unsent = wbAppends.filterNot { isInSnapshot(snap, it) }
                    actions[wb] = WorkbookReplayAction.Send(plan.copy(edits = emptyList(), appends = unsent), emptyList())
                }
            } else {
                val debits = snap.monthTabs.flatMap { month -> month.debits.map { it.toChainRow(month.tabName) } }
                val payables = snap.monthTabs.flatMap { month -> month.payables.map { it.toChainRow(month.tabName) } }
                val wbPlan = plan.copy(edits = wbEdits, appends = wbAppends)

                when (val outcome = StoredPlanReplay.check(wbPlan, debits, payables)) {
                    StoredPlanReplay.Outcome.Unprovable ->
                        return Result.Error(com.financeautomation.core.utils.UnprovableReplayException())
                    is StoredPlanReplay.Outcome.AlreadyWritten -> {
                        val added = allAppendsOnSheet(wb, snap, wbAppends)
                        if (added is Result.Error) return Result.Error(added.exception)
                        if (!(added as Result.Success).data) {
                            return Result.Error(com.financeautomation.core.utils.UnprovableReplayException())
                        }
                        actions[wb] = WorkbookReplayAction.SkipAlreadyWritten
                    }
                    is StoredPlanReplay.Outcome.Send -> {
                        if (outcome.movedFrom.isNotEmpty()) {
                            val otherEdits = updatedPlan.edits.filterNot { (targetForTab(it.tab) as? Result.Success)?.data == wb }
                            updatedPlan = updatedPlan.copy(edits = otherEdits + outcome.plan.edits)
                            resolveSyncQueueDao().updatePlanJson(itemId, AccountingPlanJsonAdapter.toJson(updatedPlan))
                        }
                        val unsent = outcome.plan.appends.filterNot { isInSnapshot(snap, it) }
                        actions[wb] = WorkbookReplayAction.Send(outcome.plan.copy(appends = unsent), outcome.movedFrom)
                    }
                }
            }
        }

        // Apply writes to workbooks that need sending
        val allMovedFrom = mutableListOf<ChainRow>()
        for (wb in distinctWbs) {
            val action = actions[wb] ?: continue
            when (action) {
                WorkbookReplayAction.SkipAlreadyWritten -> { /* already on sheet, skip */ }
                is WorkbookReplayAction.Send -> {
                    allMovedFrom.addAll(action.movedFrom)
                    val writeRes = writePlanToSingleWorkbook(wb, action.plan)
                    if (writeRes is Result.Error) return writeRes
                }
            }
        }

        // When all writes succeed (or were already written), update local DB and align
        val combinedSnapshot = if (distinctWbs.size > 1 && snapshots.containsKey(sourceId) && snapshots.containsKey(targetId)) {
            snapshots[targetId]!!.copy(monthTabs = snapshots[sourceId]!!.monthTabs + snapshots[targetId]!!.monthTabs)
        } else {
            snapshots[targetId] ?: snapshots.values.first()
        }

        applyPlanToLocalDatabase(updatedPlan)
        alignLocalAfterReplay(combinedSnapshot, updatedPlan, allMovedFrom)
        return Result.Success(Unit)
    }

    /** Whether the row an append adds is in any month tab that was read, wherever it has been moved or sorted to. */
    private fun isInSnapshot(snapshot: LedgerWorkbookSnapshot, append: com.financeautomation.domain.model.NewRow): Boolean =
        snapshot.monthTabs.any { month ->
            val ids = when (append.table) {
                TableType.DEBIT -> month.debits.map { it.uuid }
                TableType.INFLOW -> month.inflows.map { it.uuid }
                TableType.PAYABLE -> month.payables.map { it.uuid }
            }
            ids.any { it != null && it.equals(append.uuid, ignoreCase = true) }
        }

    /**
     * True only when every row the plan adds is on the sheet. One that the snapshot does not show is looked for in
     * both id columns of its own tab. An error means the ids could not be read, which says nothing either way.
     */
    private suspend fun allAppendsOnSheet(
        spreadsheetId: String,
        snapshot: LedgerWorkbookSnapshot,
        appends: List<com.financeautomation.domain.model.NewRow>
    ): Result<Boolean> {
        for (append in appends) {
            if (isInSnapshot(snapshot, append)) continue
            val (column, olderColumn) = when (append.table) {
                TableType.DEBIT -> SheetSchemaConstants.COL_LETTER_DEBIT_UUID to SheetSchemaConstants.COL_LETTER_DEBIT_UUID_V1
                TableType.INFLOW -> SheetSchemaConstants.COL_LETTER_INFLOW_UUID to SheetSchemaConstants.COL_LETTER_INFLOW_UUID_V1
                TableType.PAYABLE -> SheetSchemaConstants.COL_LETTER_PAYABLE_UUID to SheetSchemaConstants.COL_LETTER_PAYABLE_UUID_V1
            }
            var found = googleSheetsClient.findRowByUuid(spreadsheetId, append.tab, column, append.uuid)
            // A tab of the older layout can end before the newer id column
            val columnIsBeyondTheTab = found is Result.Error &&
                found.exception.message?.contains("exceeds grid limits", ignoreCase = true) == true
            if (columnIsBeyondTheTab || (found is Result.Success && found.data == null)) {
                found = googleSheetsClient.findRowByUuid(spreadsheetId, append.tab, olderColumn, append.uuid)
            }
            if (found is Result.Error) {
                val error = found.exception
                // A reply that cannot be parsed is an incomplete read, to be tried again
                return Result.Error(
                    if (error is MalformedResponseException) java.io.IOException("The id read was incomplete", error)
                    else error
                )
            }
            if ((found as Result.Success).data == null) return Result.Success(false)
        }
        return Result.Success(true)
    }

    private fun LedgerDebitRow.toChainRow(tab: String) = ChainRow(
        uuid = uuid.orEmpty(), tab = tab, row = rowNumber, text = description, party = companions,
        dateSerial = dateSerial, timeSerial = timeSerial, amount = owedToMe, status = status
    )

    private fun LedgerDebit.toChainRow(tab: String) = ChainRow(
        uuid = uuid.orEmpty(), tab = tab, row = row, text = item, party = companions,
        dateSerial = dateSerial, timeSerial = timeSerial, amount = owed, status = status
    )

    private fun LedgerPayableRow.toChainRow(tab: String) = ChainRow(
        uuid = uuid.orEmpty(), tab = tab, row = rowNumber, text = whatFor, party = paidBy,
        dateSerial = dateIncurredSerial, timeSerial = timeSerial, amount = amountIOwe, status = repaymentStatus,
        repaidDateSerial = dateRepaidSerial
    )

    /**
     * Keeps the device in step with what a replay found or wrote, also when a carry made elsewhere moved the debts.
     * [snapshot] is the sheet as read before the replay wrote [written].
     */
    private suspend fun alignLocalAfterReplay(
        snapshot: LedgerWorkbookSnapshot,
        written: AccountingPlan,
        movedFrom: List<ChainRow>
    ) {
        try {
            syncCarriedPayables(snapshot.monthTabs, emptyList(), emptyList())
            val carriedDebits = (
                movedFrom.map { it.uuid } +
                    snapshot.monthTabs.flatMap { it.debits }
                        .filter { it.status.equals("Carried Fwd", ignoreCase = true) }
                        .mapNotNull { it.uuid }
                        .filter { uuid -> written.edits.any { uuid.equals(it.uuid, ignoreCase = true) } }
                ).filter { it.isNotBlank() }
            val tDao = resolveTransactionDao()
            carriedDebits.forEach { uuid ->
                val local = tDao?.getById(uuid)
                if (local != null && local.status.equals("Pending", ignoreCase = true)) {
                    tDao?.update(local.copy(status = "Carried Fwd"))
                }
            }

            val pDao = resolvePayableDao() ?: return
            movedFrom.forEach { row ->
                val local = pDao.getByUuid(row.uuid)
                if (local != null && !local.repaymentStatus.equals("Carried Fwd", ignoreCase = true)) {
                    pDao.upsert(local.copy(repaymentStatus = "Carried Fwd", amountIOwe = row.amount))
                }
            }
            val onSheet = snapshot.monthTabs.flatMap { it.payables }
            written.edits.filter { StoredPlanReplay.isPayableColumn(it.column) && !it.uuid.isNullOrBlank() }
                .groupBy { it.uuid.orEmpty() }
                .forEach { (uuid, edits) ->
                    var debt = pDao.getByUuid(uuid) ?: return@forEach
                    for (edit in edits) {
                        debt = when (edit.column.uppercase()) {
                            SheetSchemaConstants.COL_LETTER_PAYABLE_AMOUNT_I_OWE ->
                                debt.copy(amountIOwe = (edit.value as? Number)?.toDouble() ?: debt.amountIOwe)
                            SheetSchemaConstants.COL_LETTER_PAYABLE_PAID_BY ->
                                debt.copy(paidBy = edit.value?.toString() ?: debt.paidBy)
                            SheetSchemaConstants.COL_LETTER_PAYABLE_STATUS ->
                                debt.copy(repaymentStatus = edit.value?.toString() ?: debt.repaymentStatus)
                            SheetSchemaConstants.COL_LETTER_PAYABLE_DATE_REPAID ->
                                debt.copy(dateRepaidSerial = (edit.value as? Number)?.toInt() ?: debt.dateRepaidSerial)
                            else -> debt
                        }
                    }
                    val carriedOnSheet = onSheet.any {
                        uuid.equals(it.uuid, ignoreCase = true) &&
                            it.repaymentStatus.equals("Carried Fwd", ignoreCase = true)
                    }
                    pDao.upsert(if (carriedOnSheet) debt.copy(repaymentStatus = "Carried Fwd") else debt)
                }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Diagnostics.record("AccountingSyncExecutor", "alignLocalAfterReplay failed: ${e.javaClass.simpleName}")
        }
    }

    suspend fun executeCarryForward(
        item: SyncQueueEntity,
        spreadsheetId: String
    ): Result<Unit> {
        val req = AccountingRequestJsonAdapter.carryForwardRequestFromJson(item.payloadJson)
        val targetTab = req.targetTab

        // 1. Ensure target tab exists with accounts and categories dropdowns
        val accounts = if (req.accounts.isNotEmpty()) req.accounts else accountsProvider?.invoke().orEmpty()
        val categories = if (req.categories.isNotEmpty()) req.categories else categoriesProvider?.invoke().orEmpty()
        val tabEnsureRes = googleSheetsClient.ensureMonthTabExists(spreadsheetId, targetTab, accounts, categories)
        if (tabEnsureRes is Result.Error) {
            return Result.Error(tabEnsureRes.exception)
        }

        // 1b. Guard: move debts only AFTER the new month starts in Asia/Kolkata.
        // If targetTab is in a future month, the tab is ensured above, but debts stay open in the current month.
        val targetKey = parseMonthKey(targetTab)
        if (targetKey != null) {
            val currentKolkata = java.time.Instant.ofEpochMilli(clock()).atZone(java.time.ZoneId.of("Asia/Kolkata"))
            val currentKey = currentKolkata.year * 12 + (currentKolkata.monthValue - 1)
            if (targetKey > currentKey) {
                return Result.Success(Unit)
            }
        }

        // 2. Read snapshot of workbook
        val snapRes = googleSheetsClient.readLedgerSnapshot(spreadsheetId)
        if (snapRes is Result.Error) return Result.Error(snapRes.exception)
        val snapshot = (snapRes as Result.Success).data

        var sourceTab = req.sourceTab ?: findPrecedingTab(targetTab, snapshot.monthTabs.map { it.tabName })
        var sourceSnapshot: LedgerWorkbookSnapshot = snapshot
        var sourceSpreadsheetId: String = spreadsheetId

        val sourceKey = sourceTab?.let { parseMonthKey(it) }

        // If source tab is in the previous year (e.g. Dec26 -> Jan27), source snapshot must come from previous year's workbook
        val isTargetJan = targetKey != null && (targetKey % 12 == 0)
        val isCrossYear = targetKey != null && (sourceTab == null || (sourceKey != null && sourceKey / 12 < targetKey / 12))
        if (isTargetJan && isCrossYear) {
            val targetYear = targetKey!! / 12
            val prevYear = targetYear - 1
            val prevSpreadsheetId = previousWorkbookIdProvider?.invoke(prevYear)
            if (prevSpreadsheetId.isNullOrBlank()) {
                return Result.Error(IllegalStateException("Previous year ($prevYear) workbook ID not found for carry forward to $targetTab"))
            }
            val prevSnapRes = googleSheetsClient.readLedgerSnapshot(prevSpreadsheetId)
            if (prevSnapRes is Result.Error) {
                return Result.Error(prevSnapRes.exception)
            }
            val prevSnap = (prevSnapRes as Result.Success).data
            val prevDecTab = "Dec${(prevYear % 100).toString().padStart(2, '0')}"
            if (prevSnap.monthTabs.isEmpty()) {
                return Result.Error(IllegalStateException("No source month tab found in previous year ($prevYear) workbook for carry forward"))
            }
            sourceTab = prevSnap.monthTabs.find { it.tabName.equals(sourceTab ?: prevDecTab, ignoreCase = true) }?.tabName
            sourceSnapshot = prevSnap
            sourceSpreadsheetId = prevSpreadsheetId
        }

        // Every month before the target can still hold open rows when carries were missed for one or more whole
        // months, so each of them is a source, oldest first. This uses the snapshot already read.
        val sourceMonths = sourceSnapshot.monthTabs
            .filter { month ->
                if (month.tabName.equals(targetTab, ignoreCase = true)) return@filter false
                if (month.tabName.equals(sourceTab, ignoreCase = true)) return@filter true
                val key = parseMonthKey(month.tabName)
                targetKey != null && key != null && key < targetKey
            }
            .sortedBy { parseMonthKey(it.tabName) ?: 0 }

        val existingLineage = resolveLineageDao().getAll().map { it.toDomain() }
        val appends = mutableListOf<com.financeautomation.domain.model.NewRow>()
        val edits = mutableListOf<com.financeautomation.domain.model.CellEdit>()
        val newLineage = mutableListOf<com.financeautomation.domain.model.LineageRecord>()
        for (sourceMonth in sourceMonths) {
            // A copy of one of this month's rows can only sit in a later month, up to the target
            val sourceMonthKey = parseMonthKey(sourceMonth.tabName) ?: 0
            val copyMonths = (snapshot.monthTabs + sourceSnapshot.monthTabs)
                .distinctBy { it.tabName.lowercase(Locale.US) }
                .filter { month ->
                    val key = parseMonthKey(month.tabName)
                    key != null && key > sourceMonthKey && (targetKey == null || key <= targetKey)
                }
            val result = carryForwardUseCase(
                targetTab = targetTab,
                sourceTab = sourceMonth.tabName,
                targetDebits = copyMonths.flatMap { m -> m.debits.map { it.toDomain(m.tabName) } },
                targetPayables = copyMonths.flatMap { m -> m.payables.map { it.toDomain(m.tabName) } },
                sourceDebits = sourceMonth.debits.map { it.toDomain(sourceMonth.tabName) },
                sourcePayables = sourceMonth.payables.map { it.toDomain(sourceMonth.tabName) },
                existingLineage = existingLineage
            )
            if (result.conflicts > 0) {
                return Result.Error(com.financeautomation.core.utils.CarryConflictException())
            }
            appends.addAll(result.plan.appends)
            edits.addAll(result.plan.edits)
            newLineage.addAll(result.lineageRecords)
        }

        val sheetMonths = snapshot.monthTabs +
            (if (sourceSnapshot !== snapshot) sourceSnapshot.monthTabs else emptyList())
        if (appends.isEmpty() && edits.isEmpty()) {
            syncCarriedPayables(sheetMonths, emptyList(), emptyList())
            return Result.Success(Unit)
        }

        // Apply plan: appends to target, source status edits to source (or target) workbook
        val targetYear = targetKey?.let { it / 12 }
        val applyResult = applyAccountingPlan(
            spreadsheetId = spreadsheetId,
            plan = AccountingPlan(
                edits = edits,
                appends = appends,
                sourceWorkbookId = sourceSpreadsheetId,
                nextWorkbookId = spreadsheetId,
                nextYear = targetYear
            ),
            sourceSpreadsheetId = sourceSpreadsheetId
        )
        if (applyResult is Result.Success) {
            // Persist lineage records into Room in one transaction
            if (newLineage.isNotEmpty()) {
                resolveLineageDao().insertAll(newLineage.map { LineageEntity.fromDomain(it) })
            }
            syncCarriedPayables(sheetMonths, appends, edits)
        }
        return applyResult
    }

    /**
     * Brings the local debts in line with a carry. A local debt that is still open, but whose own sheet row (same id)
     * says "Carried Fwd" or was just marked so, becomes "Carried Fwd", and the open copies the sheet holds, or just
     * received, are added when this device does not have them. Rows are matched by id only, and the evidence is what
     * the sheet says, so this also repairs debts an earlier build left open next to their copies.
     */
    private suspend fun syncCarriedPayables(
        sheetMonths: List<MonthTabSnapshot>,
        appends: List<com.financeautomation.domain.model.NewRow>,
        edits: List<com.financeautomation.domain.model.CellEdit>
    ) {
        try {
            val pDao = resolvePayableDao() ?: return
            fun key(uuid: String) = uuid.trim().lowercase()
            val carried = mutableSetOf<String>()
            sheetMonths.forEach { month ->
                month.payables.filter { it.repaymentStatus.equals("Carried Fwd", ignoreCase = true) }
                    .forEach { row -> row.uuid?.let { carried.add(key(it)) } }
            }
            edits.filter { it.column == SheetSchemaConstants.COL_LETTER_PAYABLE_STATUS && it.value == "Carried Fwd" }
                .forEach { edit -> edit.uuid?.let { carried.add(key(it)) } }

            val local = pDao.getAll().associateBy { key(it.uuid) }
            local.values.filter { debt ->
                key(debt.uuid) in carried && (
                    debt.repaymentStatus.equals("Pending", ignoreCase = true) ||
                        debt.repaymentStatus.equals("Partial", ignoreCase = true)
                    )
            }.forEach { pDao.upsert(it.copy(repaymentStatus = "Carried Fwd")) }

            sheetMonths.forEach { month ->
                month.payables.forEach { row ->
                    val uuid = row.uuid
                    val open = row.repaymentStatus.equals("Pending", ignoreCase = true) ||
                        row.repaymentStatus.equals("Partial", ignoreCase = true)
                    if (open && !uuid.isNullOrBlank() && key(uuid) !in local && key(uuid) !in carried &&
                        row.whatFor.startsWith("[Carried from", ignoreCase = true)
                    ) {
                        pDao.upsert(
                            com.financeautomation.data.local.entity.PayableEntity(
                                uuid = uuid,
                                dateIncurredSerial = row.dateIncurredSerial,
                                timeSerial = row.timeSerial,
                                paidBy = row.paidBy,
                                whatFor = row.whatFor,
                                amountIOwe = row.amountIOwe,
                                dateRepaidSerial = row.dateRepaidSerial,
                                repaymentStatus = row.repaymentStatus,
                                tabName = month.tabName,
                                sheetRowIndex = row.rowNumber
                            )
                        )
                    }
                }
            }
            appends.filter { it.table == TableType.PAYABLE && key(it.uuid) !in local }.forEach { append ->
                pDao.upsert(
                    com.financeautomation.data.local.entity.PayableEntity(
                        uuid = append.uuid,
                        dateIncurredSerial = (append.cells.getOrNull(0) as? Number)?.toInt(),
                        timeSerial = (append.cells.getOrNull(1) as? Number)?.toDouble(),
                        paidBy = append.cells.getOrNull(2)?.toString().orEmpty(),
                        whatFor = append.cells.getOrNull(3)?.toString().orEmpty(),
                        amountIOwe = (append.cells.getOrNull(4) as? Number)?.toDouble() ?: 0.0,
                        dateRepaidSerial = null,
                        repaymentStatus = "Pending",
                        tabName = append.tab,
                        sheetRowIndex = null
                    )
                )
            }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Diagnostics.record("AccountingSyncExecutor", "syncCarriedPayables failed: ${e.javaClass.simpleName}")
        }
    }

    suspend fun executeYearClose(
        item: SyncQueueEntity,
        spreadsheetId: String
    ): Result<Unit> {
        val req = AccountingRequestJsonAdapter.yearCloseRequestFromJson(item.payloadJson)
        val snapRes = googleSheetsClient.readLedgerSnapshot(spreadsheetId)
        if (snapRes is Result.Error) return Result.Error(snapRes.exception)
        val snapshot = (snapRes as Result.Success).data

        val allDebits = mapDebitsFromSnapshot(snapshot)
        val allPayables = mapPayablesFromSnapshot(snapshot)

        val statement = yearCloseUseCase(req.year, allDebits, allPayables)

        // 1. Ensure CarryFwd tab exists
        val tabsRes = googleSheetsClient.getSheetTabsWithIds(spreadsheetId)
        if (tabsRes is Result.Success) {
            if (!tabsRes.data.containsKey("CarryFwd")) {
                val addSheetReq = mapOf(
                    "addSheet" to mapOf(
                        "properties" to mapOf("title" to "CarryFwd")
                    )
                )
                googleSheetsClient.batchUpdate(spreadsheetId, listOf(addSheetReq))
            }
        }

        // 2. Write statement rows to CarryFwd tab
        val valuesMap = mapOf(
            "'CarryFwd'!A1" to statement.carryFwdSheetRows
        )
        val updateRes = googleSheetsClient.batchUpdateValues(spreadsheetId, valuesMap)
        if (updateRes is Result.Error) return Result.Error(updateRes.exception)

        // 3. Upload carry_forward_<year>.json to Google Drive folder
        val folderResult = googleDriveClient.findOrCreateFolder("FinanceAutomation")
        if (folderResult is Result.Error) {
            return Result.Error(folderResult.exception)
        }
        val folderId = (folderResult as Result.Success).data
        val fileName = "carry_forward_${req.year}.json"
        val uploadRes = googleDriveClient.uploadOrUpdateTextFile(folderId, fileName, statement.jsonContent)
        if (uploadRes is Result.Error) {
            return Result.Error(uploadRes.exception)
        }

        return Result.Success(Unit)
    }

    private val payableColumnLetters = setOf("W", "X", "Y", "Z", "AA", "AB", "AC")
    private val inflowColumnLetters = setOf("N", "O", "P", "Q", "R", "S", "T", "U")

    private fun isDebitColumn(column: String): Boolean {
        val c = column.uppercase()
        return c !in payableColumnLetters && c !in inflowColumnLetters
    }

    /** The id column of the table an edited column belongs to, and the id column of the older layout. */
    private fun uuidColumnsFor(column: String): Pair<String, String> {
        val c = column.uppercase()
        return when {
            c in payableColumnLetters ->
                SheetSchemaConstants.COL_LETTER_PAYABLE_UUID to SheetSchemaConstants.COL_LETTER_PAYABLE_UUID_V1
            c in inflowColumnLetters ->
                SheetSchemaConstants.COL_LETTER_INFLOW_UUID to SheetSchemaConstants.COL_LETTER_INFLOW_UUID_V1
            else ->
                SheetSchemaConstants.COL_LETTER_DEBIT_UUID to SheetSchemaConstants.COL_LETTER_DEBIT_UUID_V1
        }
    }

    /** Reads one id column of one tab (rows 4 down) into a map of lower case id to row number, once per apply. */
    private suspend fun loadUuidColumn(
        cache: MutableMap<Triple<String, String, String>, UuidColumn>,
        spreadsheetId: String,
        tab: String,
        colLetter: String
    ): Result<UuidColumn> {
        val key = Triple(spreadsheetId, tab, colLetter)
        cache[key]?.let { return Result.Success(it) }
        val res = googleSheetsClient.getRangeValues(spreadsheetId, "'$tab'!${colLetter}4:$colLetter")
        if (res is Result.Error) return Result.Error(res.exception)
        val map = HashMap<String, Int>()
        val cells = ArrayList<String>()
        (res as Result.Success).data.forEachIndexed { i, row ->
            val cell = row.firstOrNull()?.toString()?.trim()?.lowercase().orEmpty()
            cells.add(cell)
            if (cell.isNotEmpty()) map.putIfAbsent(cell, i + 4)
        }
        val column = UuidColumn(map, cells)
        cache[key] = column
        return Result.Success(column)
    }

    /** One id column read from row 4 down: id to row number, and the raw cell of every row read (index 0 is row 4). */
    private class UuidColumn(val rowById: Map<String, Int>, val cells: List<String>) {
        /** True when the row is inside the data read and its id cell is empty (an older row without an id). */
        fun isBlankAt(row: Int): Boolean = row >= 4 && row - 4 < cells.size && cells[row - 4].isEmpty()
    }

    internal fun resolveWorkbookForTab(
        tab: String,
        sourceWorkbookId: String,
        nextWorkbookId: String?,
        nextYear: Int?
    ): Result<String> {
        if (nextWorkbookId == null || nextWorkbookId == sourceWorkbookId) {
            return Result.Success(sourceWorkbookId)
        }
        val tabYear = parseMonthKey(tab)?.let { it / 12 }
            ?: return Result.Success(sourceWorkbookId)
        if (nextYear == null) {
            return Result.Error(com.financeautomation.core.utils.UnprovableReplayException())
        }
        return Result.Success(if (tabYear == nextYear) nextWorkbookId else sourceWorkbookId)
    }

    suspend fun writePlanToSingleWorkbook(
        spreadsheetId: String,
        plan: AccountingPlan
    ): Result<Unit> {
        // Appends first
        for (append in plan.appends) {
            val (colUuid, colUuidV1) = when (append.table) {
                TableType.DEBIT -> SheetSchemaConstants.COL_LETTER_DEBIT_UUID to SheetSchemaConstants.COL_LETTER_DEBIT_UUID_V1
                TableType.INFLOW -> SheetSchemaConstants.COL_LETTER_INFLOW_UUID to SheetSchemaConstants.COL_LETTER_INFLOW_UUID_V1
                TableType.PAYABLE -> SheetSchemaConstants.COL_LETTER_PAYABLE_UUID to SheetSchemaConstants.COL_LETTER_PAYABLE_UUID_V1
            }
            var existingCheck = googleSheetsClient.findRowByUuid(spreadsheetId, append.tab, colUuid, append.uuid)
            // A tab of the older layout can end before the newer id column
            val columnIsBeyondTheTab = existingCheck is Result.Error &&
                existingCheck.exception.message?.contains("exceeds grid limits", ignoreCase = true) == true
            if (columnIsBeyondTheTab || (existingCheck is Result.Success && existingCheck.data == null)) {
                existingCheck = googleSheetsClient.findRowByUuid(spreadsheetId, append.tab, colUuidV1, append.uuid)
            }
            if (existingCheck is Result.Error) {
                val error = existingCheck.exception
                return Result.Error(
                    if (error is MalformedResponseException) java.io.IOException("The id read was incomplete", error)
                    else error
                )
            }
            if ((existingCheck as Result.Success).data != null) {
                continue
            }

            val appendRes = when (append.table) {
                TableType.DEBIT -> googleSheetsClient.appendDebit(spreadsheetId, append.tab, append.cells, uuid = append.uuid)
                TableType.INFLOW -> googleSheetsClient.appendInflow(spreadsheetId, append.tab, append.cells, uuid = append.uuid)
                TableType.PAYABLE -> googleSheetsClient.appendPayable(spreadsheetId, append.tab, append.cells, uuid = append.uuid)
            }

            if (appendRes is Result.Error) {
                return Result.Error(appendRes.exception)
            }
        }

        // Edits second
        if (plan.edits.isNotEmpty()) {
            val settledUuidByRow = mutableMapOf<Pair<String, Int>, String>()
            for (settled in plan.settled) {
                if (!settled.uuid.isNullOrBlank()) settledUuidByRow[Pair(settled.tab, settled.row)] = settled.uuid
            }
            val columnCache = mutableMapOf<Triple<String, String, String>, UuidColumn>()

            val dateCols: Map<String, Int> = mapOf(
                "A" to SheetSchemaConstants.COL_INDEX_DEBIT_DATE,
                "N" to SheetSchemaConstants.COL_INDEX_INFLOW_DATE,
                "W" to SheetSchemaConstants.COL_INDEX_PAYABLE_DATE_INCURRED,
                "AB" to SheetSchemaConstants.COL_INDEX_PAYABLE_DATE_REPAID
            )

            val rangesWithValues = LinkedHashMap<String, List<List<Any?>>>()
            val formatReqs = mutableListOf<Map<String, Any?>>()
            var tabIdsMap: Map<String, Int>? = null

            for (edit in plan.edits) {
                val expectedUuid = edit.uuid?.takeIf { it.isNotBlank() }
                    ?: settledUuidByRow[Pair(edit.tab, edit.row)]?.takeIf { isDebitColumn(edit.column) }
                val actualRow = if (expectedUuid == null) {
                    // An older stored plan without ids: keep the planned row
                    edit.row
                } else {
                    val (primaryCol, legacyCol) = uuidColumnsFor(edit.column)
                    val primary = loadUuidColumn(columnCache, spreadsheetId, edit.tab, primaryCol)
                    if (primary is Result.Error) return Result.Error(primary.exception)
                    val primaryColumn = (primary as Result.Success).data
                    var found = primaryColumn.rowById[expectedUuid.trim().lowercase()]
                    if (found == null) {
                        val legacy = loadUuidColumn(columnCache, spreadsheetId, edit.tab, legacyCol)
                        if (legacy is Result.Error) return Result.Error(legacy.exception)
                        found = (legacy as Result.Success).data.rowById[expectedUuid.trim().lowercase()]
                    }
                    // Both id columns were read in full: the row is really gone from this tab. Not retried.
                    // An older row written before ids existed has a blank id cell at the planned row: keep the planned row.
                    if (found == null && primaryColumn.isBlankAt(edit.row)) found = edit.row
                    found ?: return Result.Error(IllegalStateException("Sheet row moved or removed in ${edit.tab}; edit not applied"))
                }
                rangesWithValues["'${edit.tab}'!${edit.column}$actualRow"] = listOf(listOf(edit.value))

                val colIdx = dateCols[edit.column.uppercase()]
                if (colIdx != null && actualRow > 0) {
                    if (tabIdsMap == null) {
                        val tabsRes = googleSheetsClient.getSheetTabsWithIds(spreadsheetId)
                        tabIdsMap = if (tabsRes is Result.Success) tabsRes.data else emptyMap()
                    }
                    val tabSheetId = tabIdsMap[edit.tab]
                    if (tabSheetId != null) {
                        formatReqs.add(
                            SheetProvisioner.createNumberFormatRequest(
                                sheetId = tabSheetId,
                                startCol = colIdx,
                                endCol = colIdx + 1,
                                formatType = "DATE",
                                pattern = "dd/mm/yyyy",
                                align = "CENTER",
                                startRow = actualRow - 1,
                                endRow = actualRow
                            )
                        )
                    }
                }
            }
            val editRes = googleSheetsClient.batchUpdateValues(spreadsheetId, rangesWithValues)
            if (editRes is Result.Error) return Result.Error(editRes.exception)
            if (formatReqs.isNotEmpty()) {
                val formatRes = googleSheetsClient.batchUpdate(spreadsheetId, formatReqs)
                if (formatRes is Result.Error) {
                    Diagnostics.record("AccountingSyncExecutor", "Format cell date error: ${formatRes.exception.javaClass.simpleName}")
                }
            }
        }
        return Result.Success(Unit)
    }

    private suspend fun applyAccountingPlan(
        spreadsheetId: String,
        plan: AccountingPlan,
        sourceSpreadsheetId: String? = null,
        nextSpreadsheetId: String? = null
    ): Result<Unit> {
        val sourceId = plan.sourceWorkbookId ?: sourceSpreadsheetId ?: spreadsheetId
        val nextId = plan.nextWorkbookId ?: plan.workbookId ?: nextSpreadsheetId
        val nextYear = plan.nextYear

        val appendsByWb = LinkedHashMap<String, MutableList<NewRow>>()
        for (append in plan.appends) {
            val wbRes = resolveWorkbookForTab(append.tab, sourceId, nextId, nextYear)
            if (wbRes is Result.Error) return Result.Error(wbRes.exception)
            val wb = (wbRes as Result.Success).data
            appendsByWb.getOrPut(wb) { mutableListOf() }.add(append)
        }

        val editsByWb = LinkedHashMap<String, MutableList<CellEdit>>()
        for (edit in plan.edits) {
            val wbRes = resolveWorkbookForTab(edit.tab, sourceId, nextId, nextYear)
            if (wbRes is Result.Error) return Result.Error(wbRes.exception)
            val wb = (wbRes as Result.Success).data
            editsByWb.getOrPut(wb) { mutableListOf() }.add(edit)
        }

        val allWbs = (appendsByWb.keys + editsByWb.keys).distinct().ifEmpty { listOf(sourceId) }

        for (wb in allWbs) {
            val wbPlan = plan.copy(
                edits = editsByWb[wb] ?: emptyList(),
                appends = appendsByWb[wb] ?: emptyList()
            )
            val writeRes = writePlanToSingleWorkbook(wb, wbPlan)
            if (writeRes is Result.Error) return writeRes
        }

        // Apply plan edits and settled references locally to Room database
        applyPlanToLocalDatabase(plan)

        return Result.Success(Unit)
    }

    open suspend fun applyPlanToLocalDatabase(plan: AccountingPlan) {
        try {
            val tDao = resolveTransactionDao() ?: return
            val editsByTabAndRow = plan.edits.groupBy { Pair(it.tab, it.row) }
            val settledByTabAndRow = plan.settled.groupBy { Pair(it.tab, it.row) }
            val allTargetTabRows = (editsByTabAndRow.keys + settledByTabAndRow.keys).distinct()

            for ((tab, rowNum) in allTargetTabRows) {
                val settledRef = settledByTabAndRow[Pair(tab, rowNum)]?.firstOrNull()
                // The row's own id decides which local row this is. Tab and row number only serve a row without an
                // id: the tab is derived from the date there, which is wrong for a carried copy.
                val knownId = settledRef?.uuid?.takeIf { it.isNotBlank() }
                    ?: editsByTabAndRow[Pair(tab, rowNum)].orEmpty()
                        .firstOrNull { isDebitColumn(it.column) && !it.uuid.isNullOrBlank() }?.uuid
                val existingTxn = if (knownId != null) tDao.getById(knownId) else tDao.getByTabAndSheetRowIndex(tab, rowNum)

                if (existingTxn != null) {
                    var updated: com.financeautomation.data.local.entity.TransactionEntity = existingTxn
                    val rowEdits = editsByTabAndRow[Pair(tab, rowNum)].orEmpty()
                    for (edit in rowEdits) {
                        val col = edit.column.uppercase()
                        updated = when (col) {
                            "D" -> updated.copy(merchant = edit.value?.toString() ?: updated.merchant)
                            "G" -> {
                                val amt = (edit.value as? Number)?.toDouble()
                                    ?: edit.value?.toString()?.toDoubleOrNull()
                                    ?: updated.totalAmount
                                updated.copy(totalAmount = amt)
                            }
                            "H" -> updated.copy(companions = edit.value?.toString() ?: updated.companions)
                            "I" -> {
                                val share = (edit.value as? Number)?.toDouble()
                                    ?: edit.value?.toString()?.toDoubleOrNull()
                                    ?: updated.myShare
                                updated.copy(myShare = share)
                            }
                            "J" -> {
                                val owed = (edit.value as? Number)?.toDouble()
                                    ?: edit.value?.toString()?.toDoubleOrNull()
                                    ?: updated.owedToMe
                                updated.copy(owedToMe = owed)
                            }
                            "K" -> updated.copy(status = edit.value?.toString() ?: updated.status)
                            else -> updated
                        }
                    }
                    if (settledRef != null) {
                        val owed = settledRef.remaining
                        val st = if (owed <= 0.0) "Settled" else "Pending"
                        updated = updated.copy(owedToMe = owed, status = st)
                    }
                    tDao.update(updated)
                }
            }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            com.financeautomation.core.utils.Diagnostics.record(
                "AccountingSyncExecutor",
                "applyPlanToLocalDatabase failed: ${e.message}"
            )
        }
    }

    private fun mapDebitsFromSnapshot(snapshot: LedgerWorkbookSnapshot): List<LedgerDebit> {
        return snapshot.monthTabs.flatMap { month ->
            month.debits.map { it.toDomain(month.tabName) }
        }
    }

    private fun mapPayablesFromSnapshot(snapshot: LedgerWorkbookSnapshot): List<LedgerPayable> {
        return snapshot.monthTabs.flatMap { month ->
            month.payables.map { it.toDomain(month.tabName) }
        }
    }

    private fun LedgerDebitRow.toDomain(tab: String): LedgerDebit {
        return LedgerDebit(
            tab = tab,
            row = rowNumber,
            uuid = uuid,
            dateSerial = dateSerial,
            timeSerial = timeSerial,
            account = account,
            item = description,
            tripTag = tripTag,
            category = category,
            total = totalAmount,
            companions = companions,
            myShare = myShare,
            owed = owedToMe,
            status = status
        )
    }

    private fun LedgerPayableRow.toDomain(tab: String): LedgerPayable {
        return LedgerPayable(
            tab = tab,
            row = rowNumber,
            uuid = uuid,
            dateIncurredSerial = dateIncurredSerial,
            timeSerial = timeSerial,
            paidBy = paidBy,
            whatFor = whatFor,
            amountOwed = amountIOwe,
            dateRepaidSerial = dateRepaidSerial,
            status = repaymentStatus
        )
    }

    companion object {
        fun parseMonthKey(tabName: String): Int? {
            val match = MONTH_TAB_REGEX.find(tabName.trim()) ?: return null
            val mmm = match.groupValues[1].lowercase(Locale.US)
            val yy = match.groupValues[2].toIntOrNull() ?: return null
            val monthIdx = when (mmm) {
                "jan" -> 0
                "feb" -> 1
                "mar" -> 2
                "apr" -> 3
                "may" -> 4
                "jun" -> 5
                "jul" -> 6
                "aug" -> 7
                "sep" -> 8
                "oct" -> 9
                "nov" -> 10
                "dec" -> 11
                else -> return null
            }
            return (2000 + yy) * 12 + monthIdx
        }
    }

    fun findPrecedingTab(targetTab: String, availableTabs: List<String>): String? {
        val targetKey = parseMonthKey(targetTab)
        if (targetKey != null) {
            val precedingTabs = availableTabs
                .mapNotNull { tab -> parseMonthKey(tab)?.let { key -> tab to key } }
                .filter { (_, key) -> key < targetKey }
            return precedingTabs.maxByOrNull { (_, key) -> key }?.first
        }
        val targetIdx = availableTabs.indexOfFirst { it.equals(targetTab, ignoreCase = true) }
        return if (targetIdx > 0) {
            availableTabs[targetIdx - 1]
        } else {
            availableTabs.firstOrNull { !it.equals(targetTab, ignoreCase = true) }
        }
    }

    /**
     * Restores an income / credit row to Table 2 (Cols M-T) without running the settlement waterfall.
     * Preserves the stored hidden UUID in column AD. Idempotent: skips if row with UUID already exists.
     */
    suspend fun executeRestoreInflow(
        item: SyncQueueEntity,
        spreadsheetId: String,
        tabName: String,
        settledDebts: Boolean = false
    ): Result<Unit> {
        val inDao = resolveInflowDao()
            ?: return Result.Error(IllegalStateException("InflowDao or provider must be supplied"))
        val entity = inDao.getById(item.transactionId)
            ?: return Result.Success(Unit)
        val existingCheck = googleSheetsClient.findRowByUuid(spreadsheetId, tabName, SheetSchemaConstants.COL_LETTER_INFLOW_UUID, entity.id)
            .let { res ->
                if (res is Result.Success && res.data != null) res
                else googleSheetsClient.findRowByUuid(spreadsheetId, tabName, SheetSchemaConstants.COL_LETTER_INFLOW_UUID_V1, entity.id)
            }
        if (existingCheck is Result.Success && existingCheck.data != null) {
            return Result.Success(Unit)
        } else if (existingCheck is Result.Error) {
            return Result.Error(existingCheck.exception)
        }

        val cells = restoreInflowCells(entity, settledDebts)
        val appendRes = googleSheetsClient.appendInflow(spreadsheetId, tabName, cells, uuid = entity.id)
        return when (appendRes) {
            is Result.Success -> Result.Success(Unit)
            is Result.Error -> Result.Error(appendRes.exception)
            is Result.Loading -> Result.Loading
        }
    }

    /**
     * Restores a payable row to Table 3 (Cols V-AB) without modifying other rows.
     * Preserves the stored hidden UUID in column AE. Idempotent: skips if row with UUID already exists.
     */
    suspend fun executeRestorePayable(
        item: SyncQueueEntity,
        spreadsheetId: String,
        tabName: String,
        asCopied: com.financeautomation.data.local.entity.PayableEntity? = null
    ): Result<Unit> {
        val pDao = resolvePayableDao()
            ?: return Result.Error(IllegalStateException("PayableDao or provider must be supplied"))
        val entity = asCopied ?: pDao.getByUuid(item.transactionId)
            ?: return Result.Success(Unit)

        val existingCheck = googleSheetsClient.findRowByUuid(spreadsheetId, tabName, SheetSchemaConstants.COL_LETTER_PAYABLE_UUID, entity.uuid)
            .let { res ->
                if (res is Result.Success && res.data != null) res
                else googleSheetsClient.findRowByUuid(spreadsheetId, tabName, SheetSchemaConstants.COL_LETTER_PAYABLE_UUID_V1, entity.uuid)
            }
        if (existingCheck is Result.Success && existingCheck.data != null) {
            return Result.Success(Unit)
        } else if (existingCheck is Result.Error) {
            return Result.Error(existingCheck.exception)
        }

        val cells = restorePayableCells(entity)
        val appendRes = googleSheetsClient.appendPayable(spreadsheetId, tabName, cells, uuid = entity.uuid)
        return when (appendRes) {
            is Result.Success -> Result.Success(Unit)
            is Result.Error -> Result.Error(appendRes.exception)
            is Result.Loading -> Result.Loading
        }
    }
}

/** An income as it is copied to a sheet: a voided one has no amount and "[Void]" before its reason. */
internal fun restoreInflowCells(
    entity: com.financeautomation.data.local.entity.InflowEntity,
    settledDebts: Boolean = false
): List<Any?> {
    val isVoid = entity.status.equals("VOID", ignoreCase = true)
    val at = java.time.Instant.ofEpochMilli(entity.timestamp).atZone(com.financeautomation.core.utils.DateSerialUtils.SHEET_ZONE)
    return listOf(
        com.financeautomation.core.utils.DateSerialUtils.toDateSerial(at.toLocalDate()),
        com.financeautomation.core.utils.DateSerialUtils.toTimeSerial(at.toLocalTime()),
        entity.account,
        entity.inflowType,
        entity.source,
        if (isVoid && !entity.note.startsWith("[Void] ")) "[Void] ${entity.note}" else entity.note,
        if (isVoid) 0.0 else entity.amount,
        if (settledDebts && !isVoid) com.financeautomation.data.repository.SettledInflowMarker.COPIED_LINKED_TEXT else ""
    )
}

internal fun restorePayableCells(entity: com.financeautomation.data.local.entity.PayableEntity): List<Any?> = listOf(
    entity.dateIncurredSerial ?: "",
    entity.timeSerial ?: "",
    entity.paidBy,
    entity.whatFor,
    entity.amountIOwe,
    entity.dateRepaidSerial ?: "",
    entity.repaymentStatus
)

/** Replaces the id of the Table 2 append in this plan with [inflowId] (ignored when blank). */
internal fun AccountingPlan.withInflowRowUuid(inflowId: String): AccountingPlan {
    if (inflowId.isBlank()) return this
    return copy(appends = appends.map { if (it.table == TableType.INFLOW) it.copy(uuid = inflowId) else it })
}
