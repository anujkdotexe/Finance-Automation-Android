package com.financeautomation.data.remote

import com.financeautomation.core.constants.SheetSchemaConstants
import com.financeautomation.core.model.Result
import com.financeautomation.core.utils.DateSerialUtils
import com.financeautomation.data.local.dao.SubscriptionCycleDao
import com.financeautomation.data.local.dao.SubscriptionDao
import com.financeautomation.data.local.dao.SyncQueueDao
import com.financeautomation.data.local.entity.SubscriptionCycleEntity
import com.financeautomation.data.local.entity.SubscriptionEntity
import com.financeautomation.data.local.entity.SyncQueueEntity
import com.financeautomation.data.repository.SubscriptionRepositoryImpl
import com.financeautomation.data.repository.TransactionRepositoryImpl
import com.financeautomation.domain.model.ConfigRow
import com.financeautomation.domain.model.Subscription
import com.financeautomation.domain.model.SubscriptionCycleState
import com.financeautomation.domain.model.SubscriptionFrequency
import com.financeautomation.domain.repository.ConfigRepository
import com.financeautomation.domain.repository.ConfigSyncLocalGateway
import com.financeautomation.domain.repository.DirtyConfigSnapshot
import com.financeautomation.domain.repository.PreferencesRepository
import com.financeautomation.domain.repository.SubscriptionRepository
import com.financeautomation.domain.usecase.SyncConfigUseCase
import com.financeautomation.testutil.InMemoryInflowDao
import com.financeautomation.testutil.InMemoryLineageDao
import com.financeautomation.testutil.InMemoryPayableDao
import com.financeautomation.testutil.InMemoryQueueDao
import com.financeautomation.testutil.InMemoryTransactionDao
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.concurrent.ConcurrentHashMap

/**
 * Tests checking the exact VALUES written to Column P (Calculated Next Due) after:
 * - pay
 * - link a captured payment
 * - dismiss
 * - due today and paid
 * - paid early
 * - pay while offline then sync
 * - failed write then retry
 * - workbook upgrade (never shrinking existing rows)
 */
class SubscriptionsColumnPIntegrationTest {

    // Test clock fixed to 2026-11-20
    private val fixedInstant = Instant.parse("2026-11-20T10:00:00Z")
    private val clock = Clock.fixed(fixedInstant, ZoneOffset.UTC)
    private val todayEpochDay = LocalDate.of(2026, 11, 20).toEpochDay()
    private val testScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    private class InMemorySubDao : SubscriptionDao {
        val subs = ConcurrentHashMap<String, SubscriptionEntity>()
        private val flow = MutableStateFlow<List<SubscriptionEntity>>(emptyList())

        private fun updateFlow() { flow.value = subs.values.sortedBy { it.name } }

        override fun getSubscriptionsFlow(): Flow<List<SubscriptionEntity>> = flow
        override suspend fun getAll(): List<SubscriptionEntity> = subs.values.sortedBy { it.name }
        override suspend fun getActive(): List<SubscriptionEntity> = subs.values.filter { it.active }
        override suspend fun getById(id: String): SubscriptionEntity? = subs[id]
        override suspend fun insert(subscription: SubscriptionEntity) { subs[subscription.id] = subscription; updateFlow() }
        override suspend fun update(subscription: SubscriptionEntity) { subs[subscription.id] = subscription; updateFlow() }
        override suspend fun deleteById(id: String) { subs.remove(id); updateFlow() }
        override suspend fun getDirtySubscriptions(): List<SubscriptionEntity> = subs.values.filter { it.dirty != 0 }
        override suspend fun markClean(ids: List<String>) {
            ids.forEach { id -> subs[id]?.let { subs[id] = it.copy(dirty = 0) } }
            updateFlow()
        }
    }

    private class InMemorySubCycleDao : SubscriptionCycleDao {
        val cycles = ConcurrentHashMap<String, SubscriptionCycleEntity>()
        private val flow = MutableStateFlow<List<SubscriptionCycleEntity>>(emptyList())

        private fun updateFlow() { flow.value = cycles.values.sortedBy { it.dueEpochDay } }

        override fun getOpenCyclesFlow(): Flow<List<SubscriptionCycleEntity>> = flow
        override fun getNeedsReviewCyclesFlow(): Flow<List<SubscriptionCycleEntity>> = flow
        override suspend fun getById(id: String): SubscriptionCycleEntity? = cycles[id]
        override suspend fun getInWindow(from: Long, to: Long): List<SubscriptionCycleEntity> =
            cycles.values.filter { it.dueEpochDay in from..to }.sortedBy { it.dueEpochDay }
        override suspend fun getDueUpTo(epochDay: Long): List<SubscriptionCycleEntity> =
            cycles.values.filter { it.state == "DUE" && it.dueEpochDay <= epochDay }.sortedBy { it.dueEpochDay }
        override suspend fun getOpenForSubscription(subscriptionId: String): List<SubscriptionCycleEntity> =
            cycles.values.filter { it.subscriptionId == subscriptionId && it.state in listOf("DUE", "NEEDS_REVIEW") }
        override suspend fun insertIgnore(cycle: SubscriptionCycleEntity): Long {
            val exists = cycles.values.any { it.subscriptionId == cycle.subscriptionId && it.dueEpochDay == cycle.dueEpochDay }
            if (exists) return -1L
            cycles[cycle.id] = cycle
            updateFlow()
            return 1L
        }
        override suspend fun update(cycle: SubscriptionCycleEntity) { cycles[cycle.id] = cycle; updateFlow() }
        override suspend fun setState(id: String, state: String, remindCount: Int, updatedAt: Long) {
            cycles[id]?.let { cycles[id] = it.copy(state = state, remindCount = remindCount, updatedAt = updatedAt) }
            updateFlow()
        }
        override suspend fun markPaid(id: String, transactionId: String, updatedAt: Long) {
            cycles[id]?.let { cycles[id] = it.copy(state = "PAID", transactionId = transactionId, updatedAt = updatedAt) }
            updateFlow()
        }
        override suspend fun releaseTransactions(transactionIds: List<String>, updatedAt: Long) {
            cycles.values.filter { it.transactionId in transactionIds }.forEach {
                cycles[it.id] = it.copy(state = "SKIPPED", transactionId = null, updatedAt = updatedAt)
            }
            updateFlow()
        }
        override suspend fun deleteForSubscription(subscriptionId: String) {
            cycles.values.filter { it.subscriptionId == subscriptionId }.forEach { cycles.remove(it.id) }
            updateFlow()
        }
    }

    private class RecordingSheetsClient : GoogleSheetsClient(okHttpClient = OkHttpClient()) {
        var failWrites = false
        var writeError: Exception = java.io.IOException("Network unreachable")
        var lastWrittenNextDue: Map<String, Long?> = emptyMap()
        var lastWrittenRows: List<List<Any?>> = emptyList()

        override suspend fun ensureSubscriptionsTabExists(spreadsheetId: String, accounts: List<String>, year: Int?): Result<Boolean> = Result.Success(true)
        override suspend fun readSubscriptionsTab(spreadsheetId: String): Result<List<SheetSubscriptionRow>> = Result.Success(emptyList())

        override suspend fun writeSubscriptionsTab(
            spreadsheetId: String,
            subscriptions: List<Subscription>,
            accounts: List<String>,
            year: Int?,
            nextDueEpochDays: Map<String, Long?>
        ): Result<Unit> {
            if (failWrites) {
                return Result.Error(writeError)
            }
            lastWrittenNextDue = nextDueEpochDays
            lastWrittenRows = subscriptions.mapIndexed { idx, sub ->
                SheetProvisioner.buildSubscriptionRowValues(
                    sub = sub,
                    row1BasedIndex = idx + SheetSchemaConstants.SUBSCRIPTIONS_DATA_START_ROW_INDEX + 1,
                    year = year ?: 2026,
                    calculatedNextDueEpochDay = nextDueEpochDays[sub.id]
                )
            }
            return Result.Success(Unit)
        }

        override suspend fun ensureTripsTabExists(spreadsheetId: String, year: Int?): Result<Boolean> = Result.Success(true)
        override suspend fun readTripsTab(spreadsheetId: String): Result<List<SheetTripRow>> = Result.Success(emptyList())
        override suspend fun writeTripsTab(spreadsheetId: String, trips: List<com.financeautomation.domain.model.TripTag>, repaidMap: Map<String, Double>, topCategoryMap: Map<String, String>, year: Int?): Result<Unit> = Result.Success(Unit)
        override suspend fun readLedgerSnapshot(spreadsheetId: String, tabFilter: ((String) -> Boolean)?): Result<LedgerWorkbookSnapshot> =
            Result.Success(LedgerWorkbookSnapshot(spreadsheetId = spreadsheetId, monthTabs = emptyList()))
        override suspend fun updateCell(spreadsheetId: String, tabName: String, cellCoordinate: String, value: Any?, valueInputOption: String): Result<Unit> = Result.Success(Unit)
    }

    private class TestHarness(
        clock: Clock,
        testScope: CoroutineScope,
        debounceMs: Long = 0L
    ) {
        val subDao = InMemorySubDao()
        val cycleDao = InMemorySubCycleDao()
        val qDao = InMemoryQueueDao()
        val tDao = InMemoryTransactionDao()
        val pDao = InMemoryPayableDao()
        val iDao = InMemoryInflowDao()
        val lDao = InMemoryLineageDao()
        val sheets = RecordingSheetsClient()
        val prefs = mutableMapOf<String, String?>("spreadsheet_id" to "test_sheet_id")

        @Suppress("UNCHECKED_CAST")
        val prefsRepo: PreferencesRepository = Proxy.newProxyInstance(
            PreferencesRepository::class.java.classLoader,
            arrayOf(PreferencesRepository::class.java)
        ) { _, method, args ->
            when (method.name) {
                "getPreference" -> prefs[args!![0] as String]
                "setPreference" -> { prefs[args!![0] as String] = args[1] as String?; null }
                "getDefaultAccount" -> flowOf("Cash")
                "getDefaultAccountSync" -> "Cash"
                "getGoogleAccountEmailSync" -> "test@example.com"
                "getSpreadsheetIdSync", "getSpreadsheetIdForYearSync" -> "test_sheet_id"
                else -> null
            }
        } as PreferencesRepository

        var subRepo: SubscriptionRepositoryImpl? = null

        val subCoordinator = SubscriptionsSheetSyncCoordinator(
            googleSheetsClient = sheets,
            subscriptionRepository = object : SubscriptionRepository {
                override fun observeSubscriptions(): Flow<List<Subscription>> = subRepo!!.observeSubscriptions()
                override fun observeOpenCycles() = subRepo!!.observeOpenCycles()
                override fun observeNeedsReviewCycles() = subRepo!!.observeNeedsReviewCycles()
                override suspend fun getSubscription(id: String) = subRepo!!.getSubscription(id)
                override suspend fun getActiveSubscriptions() = subRepo!!.getActiveSubscriptions()
                override suspend fun upsertSubscription(subscription: Subscription) = subRepo!!.upsertSubscription(subscription)
                override suspend fun deleteSubscription(id: String) = subRepo!!.deleteSubscription(id)
                override suspend fun getCycle(id: String) = subRepo!!.getCycle(id)
                override suspend fun getCycleWithSubscription(id: String) = subRepo!!.getCycleWithSubscription(id)
                override suspend fun markCyclePaid(cycleId: String, transactionId: String) = subRepo!!.markCyclePaid(cycleId, transactionId)
                override suspend fun markCyclePaidForSubscription(subscriptionId: String, nowEpochDay: Long, transactionId: String) =
                    subRepo!!.markCyclePaidForSubscription(subscriptionId, nowEpochDay, transactionId)
                override suspend fun setCycleState(cycleId: String, state: SubscriptionCycleState, remindCount: Int?) =
                    subRepo!!.setCycleState(cycleId, state, remindCount)
                override suspend fun getCyclesInWindow(fromEpochDay: Long, toEpochDay: Long) = subRepo!!.getCyclesInWindow(fromEpochDay, toEpochDay)
                override suspend fun getDueCyclesUpTo(epochDay: Long) = subRepo!!.getDueCyclesUpTo(epochDay)
                override suspend fun createCycleIfMissing(subscriptionId: String, dueEpochDay: Long) = subRepo!!.createCycleIfMissing(subscriptionId, dueEpochDay)
                override suspend fun updateCycle(cycle: com.financeautomation.domain.model.SubscriptionCycle) = subRepo!!.updateCycle(cycle)
                override suspend fun skipPausedCycles(subscriptionId: String, fromEpochDay: Long, toEpochDay: Long) =
                    subRepo!!.skipPausedCycles(subscriptionId, fromEpochDay, toEpochDay)
            },
            preferencesRepository = prefsRepo,
            clock = clock,
            ioDispatcher = Dispatchers.Unconfined
        )

        val configRepo = object : ConfigRepository {
            override suspend fun readAll(spreadsheetId: String): Result<List<ConfigRow>> = Result.Success(emptyList())
            override suspend fun upsert(spreadsheetId: String, rows: List<ConfigRow>): Result<Set<String>> = Result.Success(emptySet())
            override suspend fun tombstone(spreadsheetId: String, type: String, key: String, deviceId: String): Result<Unit> = Result.Success(Unit)
        }

        val dummyGateway = object : ConfigSyncLocalGateway {
            override suspend fun getDirtySnapshot() = DirtyConfigSnapshot(
                accounts = emptyList(),
                categories = emptyList(),
                companions = emptyList(),
                tripTags = emptyList(),
                preferences = emptyList(),
                subscriptions = emptyList()
            )
            override suspend fun recordTombstone(type: String, key: String, updatedAt: Long) {}
            override suspend fun markAccountsClean(ids: List<String>) {}
            override suspend fun markCategoriesClean(ids: List<String>) {}
            override suspend fun markCompanionsClean(ids: List<String>) {}
            override suspend fun markTripTagsClean(ids: List<String>) {}
            override suspend fun markPreferencesClean(keys: List<String>) {}
            override suspend fun markSubscriptionsClean(ids: List<String>) {}
            override suspend fun applyRemoteAccount(name: String, lastFour: String?, isDefault: Boolean, isArchived: Boolean, displayOrder: Int, updatedAt: Long, deleted: Boolean) {}
            override suspend fun applyRemoteCategory(name: String, excludedFromBurn: Boolean, isDefault: Boolean, isArchived: Boolean, displayOrder: Int, updatedAt: Long, deleted: Boolean, iconName: String) {}
            override suspend fun applyRemoteCompanion(name: String, isArchived: Boolean, updatedAt: Long, deleted: Boolean) {}
            override suspend fun applyRemoteTripTag(name: String, isActive: Boolean, isArchived: Boolean, updatedAt: Long, deleted: Boolean) {}
            override suspend fun applyRemoteSubscription(subscription: Subscription, updatedAt: Long, deleted: Boolean) {}
            override suspend fun applyRemotePreference(key: String, value: String?, updatedAt: Long, deleted: Boolean) {}
            override suspend fun markAllLocalItemsDirty() {}
        }

        val syncConfigUseCase = SyncConfigUseCase(
            configRepository = configRepo,
            localGateway = dummyGateway,
            preferencesRepository = prefsRepo,
            ioDispatcher = Dispatchers.Unconfined
        )

        val configSyncCoordinator = ConfigSyncCoordinator(
            syncConfigUseCase = syncConfigUseCase,
            syncQueueDao = qDao,
            localGateway = dummyGateway,
            applicationScope = testScope,
            ioDispatcher = Dispatchers.Unconfined,
            defaultDebounceMs = debounceMs
        )

        val txnRepo = TransactionRepositoryImpl(
            transactionDao = tDao,
            syncQueueDao = qDao,
            payableDao = pDao,
            inflowDao = iDao,
            lineageDao = lDao,
            googleSheetsClient = sheets,
            preferencesRepository = prefsRepo,
            accountingSyncExecutor = AccountingSyncExecutor(
                googleSheetsClient = sheets,
                googleDriveClient = GoogleDriveClient(OkHttpClient(), null),
                syncQueueDao = qDao,
                lineageDao = lDao,
                transactionDao = tDao,
                payableDao = pDao,
                clock = { clock.millis() }
            ),
            subscriptionsSheetSyncCoordinator = subCoordinator,
            syncConfigUseCase = syncConfigUseCase,
            ioDispatcher = Dispatchers.Unconfined,
            clock = { clock.millis() }
        )

        init {
            subRepo = SubscriptionRepositoryImpl(
                subscriptionDaoProvider = { subDao },
                cycleDaoProvider = { cycleDao },
                configSyncCoordinatorProvider = { configSyncCoordinator },
                localGatewayProvider = { dummyGateway },
                ioDispatcher = Dispatchers.Unconfined,
                clock = { clock.millis() }
            )
        }

        suspend fun sync() = txnRepo.syncPendingTransactions(userInitiated = true)
    }

    @Test
    fun pay_marksCyclePaid_advancesColumnPToNextCycle() = runBlocking {
        val h = TestHarness(clock, testScope)
        // Subscription due Nov 15 (5 days ago, overdue)
        val anchor = LocalDate.of(2026, 11, 15).toEpochDay()
        val sub = Subscription(
            id = "sub_netflix",
            name = "Netflix",
            amount = 649.0,
            frequency = SubscriptionFrequency.MONTHLY,
            anchorEpochDay = anchor,
            account = "SBI",
            active = true
        )
        h.subRepo!!.upsertSubscription(sub)
        val cycle = SubscriptionCycleEntity(
            id = "cyc_netflix_nov",
            subscriptionId = "sub_netflix",
            dueEpochDay = anchor,
            state = SubscriptionCycleState.DUE.name,
            transactionId = null,
            remindCount = 0,
            updatedAt = clock.millis()
        )
        h.cycleDao.insertIgnore(cycle)

        // Initial sync: Column P has overdue date Nov 15
        h.sync()
        val initialRow = h.sheets.lastWrittenRows.first()
        val initialColP = initialRow[SheetSchemaConstants.COL_INDEX_SUB_CALCULATED_NEXT_DUE]
        val expectedNov15Serial = DateSerialUtils.toDateSerial(LocalDate.of(2026, 11, 15))
        assertEquals(expectedNov15Serial, initialColP)

        // User marks cycle paid
        h.subRepo!!.markCyclePaid("cyc_netflix_nov", "txn_netflix_paid")

        // Sync mirrors to sheet
        h.sync()

        // Column P must now show the next monthly cycle: Dec 15
        val updatedRow = h.sheets.lastWrittenRows.first()
        val updatedColP = updatedRow[SheetSchemaConstants.COL_INDEX_SUB_CALCULATED_NEXT_DUE]
        val expectedDec15Serial = DateSerialUtils.toDateSerial(LocalDate.of(2026, 12, 15))
        assertEquals("Column P must advance to Dec 15 after payment", expectedDec15Serial, updatedColP)
    }

    @Test
    fun linkCapturedPayment_marksCyclePaidForSubscription_advancesColumnP() = runBlocking {
        val h = TestHarness(clock, testScope)
        val anchor = LocalDate.of(2026, 11, 10).toEpochDay()
        val sub = Subscription(
            id = "sub_spotify",
            name = "Spotify",
            amount = 119.0,
            frequency = SubscriptionFrequency.MONTHLY,
            anchorEpochDay = anchor,
            account = "SBI",
            active = true
        )
        h.subRepo!!.upsertSubscription(sub)
        h.cycleDao.insertIgnore(
            SubscriptionCycleEntity(
                id = "cyc_spotify_nov",
                subscriptionId = "sub_spotify",
                dueEpochDay = anchor,
                state = SubscriptionCycleState.DUE.name,
                transactionId = null,
                remindCount = 0,
                updatedAt = clock.millis()
            )
        )

        // Link a captured payment
        h.subRepo!!.markCyclePaidForSubscription("sub_spotify", anchor, "txn_spotify_captured")
        h.sync()

        // Column P advances to Dec 10
        val updatedRow = h.sheets.lastWrittenRows.first()
        val colP = updatedRow[SheetSchemaConstants.COL_INDEX_SUB_CALCULATED_NEXT_DUE]
        val expectedDec10Serial = DateSerialUtils.toDateSerial(LocalDate.of(2026, 12, 10))
        assertEquals("Column P must advance to Dec 10 when payment is linked", expectedDec10Serial, colP)
    }

    private fun monthly(id: String) = Subscription(
        id = id,
        name = "Plan",
        amount = 100.0,
        frequency = SubscriptionFrequency.MONTHLY,
        anchorEpochDay = LocalDate.of(2026, 11, 5).toEpochDay(),
        account = "Cash",
        active = true
    )

    private suspend fun TestHarness.waitingPushes() =
        qDao.getAllPending().filter { it.operationType == SyncQueueEntity.OP_CONFIG_PUSH }

    @Test
    fun aChangeIsQueuedAtOnce_notAfterTheDelay() = runBlocking {
        val h = TestHarness(clock, testScope, debounceMs = 60_000L)

        h.subRepo!!.upsertSubscription(monthly("sub_plan"))

        assertEquals(1, h.waitingPushes().size)
    }

    @Test
    fun aLaterChangeReplacesTheWaitingUpdate_soOneBeingSentCannotSwallowIt() = runBlocking {
        val h = TestHarness(clock, testScope, debounceMs = 60_000L)
        h.subRepo!!.upsertSubscription(monthly("sub_plan"))
        val first = h.waitingPushes().single().id

        h.subRepo!!.upsertSubscription(monthly("sub_other"))

        val second = h.waitingPushes().single().id
        org.junit.Assert.assertNotEquals(first, second)
    }

    private suspend fun TestHarness.pushFailingWithThenAnotherEntry(error: Exception): Boolean {
        subRepo!!.upsertSubscription(monthly("sub_plan"))
        sheets.failWrites = true
        sheets.writeError = error
        // Stands for any later entry: one whose expense is gone is dropped as soon as the queue reaches it
        qDao.insert(
            SyncQueueEntity(
                transactionId = "txn_later",
                operationType = SyncQueueEntity.OP_INSERT,
                payloadJson = "txn_later",
                status = SyncQueueEntity.STATUS_PENDING,
                createdAt = Long.MAX_VALUE
            )
        )
        sync()
        return qDao.getAllPending().none { it.transactionId == "txn_later" }
    }

    @Test
    fun aServerErrorOnTheSubscriptionsTabDoesNotHoldBackLaterEntries() = runBlocking {
        val h = TestHarness(clock, testScope)

        val reached = h.pushFailingWithThenAnotherEntry(GoogleSheetsApiException(503, "Server error"))

        org.junit.Assert.assertTrue("the later entry was held back", reached)
        assertEquals(1, h.waitingPushes().size)
    }

    @Test
    fun aRateLimitStillPausesTheQueue() = runBlocking {
        val h = TestHarness(clock, testScope)

        val reached = h.pushFailingWithThenAnotherEntry(GoogleSheetsApiException(429, "Rate limit"))

        org.junit.Assert.assertFalse("the queue must wait for the limit", reached)
    }

    @Test
    fun dismiss_skipsDismissedCycleInNextDue() = runBlocking {
        val h = TestHarness(clock, testScope)
        val anchor = LocalDate.of(2026, 11, 5).toEpochDay()
        val sub = Subscription(
            id = "sub_gym",
            name = "Gym",
            amount = 1500.0,
            frequency = SubscriptionFrequency.MONTHLY,
            anchorEpochDay = anchor,
            account = "Cash",
            active = true
        )
        h.subRepo!!.upsertSubscription(sub)
        h.cycleDao.insertIgnore(
            SubscriptionCycleEntity(
                id = "cyc_gym_nov",
                subscriptionId = "sub_gym",
                dueEpochDay = anchor,
                state = SubscriptionCycleState.DUE.name,
                transactionId = null,
                remindCount = 0,
                updatedAt = clock.millis()
            )
        )

        h.sync()
        h.sheets.lastWrittenRows = emptyList()

        // User dismisses cycle (transitions to SKIPPED)
        h.subRepo!!.setCycleState("cyc_gym_nov", SubscriptionCycleState.SKIPPED)
        h.sync()

        // Column P advances to Dec 5, skipping dismissed Nov 5
        val updatedRow = h.sheets.lastWrittenRows.first()
        val colP = updatedRow[SheetSchemaConstants.COL_INDEX_SUB_CALCULATED_NEXT_DUE]
        val expectedDec5Serial = DateSerialUtils.toDateSerial(LocalDate.of(2026, 12, 5))
        assertEquals("Column P must advance to Dec 5 after dismissal", expectedDec5Serial, colP)
    }

    @Test
    fun dueTodayAndPaid_skipsTodayAndAdvancesToNextCycle() = runBlocking {
        val h = TestHarness(clock, testScope)
        // Today is Nov 20. Subscription is due today.
        val todayEpoch = LocalDate.of(2026, 11, 20).toEpochDay()
        val sub = Subscription(
            id = "sub_icloud",
            name = "iCloud",
            amount = 75.0,
            frequency = SubscriptionFrequency.MONTHLY,
            anchorEpochDay = todayEpoch,
            account = "SBI",
            active = true
        )
        h.subRepo!!.upsertSubscription(sub)
        h.cycleDao.insertIgnore(
            SubscriptionCycleEntity(
                id = "cyc_icloud_today",
                subscriptionId = "sub_icloud",
                dueEpochDay = todayEpoch,
                state = SubscriptionCycleState.DUE.name,
                transactionId = null,
                remindCount = 0,
                updatedAt = clock.millis()
            )
        )

        // User pays today's cycle
        h.subRepo!!.markCyclePaid("cyc_icloud_today", "txn_icloud_paid")
        h.sync()

        // Column P must NOT say today (Nov 20). It must advance to next month: Dec 20!
        val updatedRow = h.sheets.lastWrittenRows.first()
        val colP = updatedRow[SheetSchemaConstants.COL_INDEX_SUB_CALCULATED_NEXT_DUE]
        val expectedDec20Serial = DateSerialUtils.toDateSerial(LocalDate.of(2026, 12, 20))
        assertEquals("Due today and paid must advance to Dec 20 in Column P", expectedDec20Serial, colP)
    }

    @Test
    fun paidEarly_skipsFuturePaidDateAndAdvancesToCycleAfterThat() = runBlocking {
        val h = TestHarness(clock, testScope)
        // Today is Nov 20. Subscription is due Nov 25 (5 days ahead).
        val futureDue = LocalDate.of(2026, 11, 25).toEpochDay()
        val sub = Subscription(
            id = "sub_prime",
            name = "Prime",
            amount = 299.0,
            frequency = SubscriptionFrequency.MONTHLY,
            anchorEpochDay = futureDue,
            account = "SBI",
            active = true
        )
        h.subRepo!!.upsertSubscription(sub)
        h.cycleDao.insertIgnore(
            SubscriptionCycleEntity(
                id = "cyc_prime_early",
                subscriptionId = "sub_prime",
                dueEpochDay = futureDue,
                state = SubscriptionCycleState.DUE.name,
                transactionId = null,
                remindCount = 0,
                updatedAt = clock.millis()
            )
        )

        // User pays early
        h.subRepo!!.markCyclePaid("cyc_prime_early", "txn_prime_early")
        h.sync()

        // Column P must skip Nov 25 and show Dec 25
        val updatedRow = h.sheets.lastWrittenRows.first()
        val colP = updatedRow[SheetSchemaConstants.COL_INDEX_SUB_CALCULATED_NEXT_DUE]
        val expectedDec25Serial = DateSerialUtils.toDateSerial(LocalDate.of(2026, 12, 25))
        assertEquals("Paid early must advance past future paid date to Dec 25", expectedDec25Serial, colP)
    }

    @Test
    fun payWhileOfflineThenSync_durablePushDeliversColumnP() = runBlocking {
        val h = TestHarness(clock, testScope)
        val anchor = LocalDate.of(2026, 11, 15).toEpochDay()
        val sub = Subscription(
            id = "sub_offline",
            name = "Newspaper",
            amount = 300.0,
            frequency = SubscriptionFrequency.MONTHLY,
            anchorEpochDay = anchor,
            account = "Cash",
            active = true
        )
        h.subRepo!!.upsertSubscription(sub)
        h.cycleDao.insertIgnore(
            SubscriptionCycleEntity(
                id = "cyc_offline_1",
                subscriptionId = "sub_offline",
                dueEpochDay = anchor,
                state = SubscriptionCycleState.DUE.name,
                transactionId = null,
                remindCount = 0,
                updatedAt = clock.millis()
            )
        )

        // Initial sync when online
        h.sync()
        assertEquals(
            DateSerialUtils.toDateSerial(LocalDate.of(2026, 11, 15)),
            h.sheets.lastWrittenRows.first()[SheetSchemaConstants.COL_INDEX_SUB_CALCULATED_NEXT_DUE]
        )

        // Go offline
        h.sheets.failWrites = true

        // User marks paid while offline
        h.subRepo!!.markCyclePaid("cyc_offline_1", "txn_offline_paid")

        // Sync fails because device is offline
        val offlineRes = h.sync()
        assertTrue(offlineRes is Result.Error)

        // Queue has durable OP_CONFIG_PUSH item waiting
        assertTrue(h.qDao.countPendingOperations(SyncQueueEntity.OP_CONFIG_PUSH) > 0)

        // Come back online
        h.sheets.failWrites = false

        // Sync succeeds and mirrors updated Column P to sheet
        val onlineRes = h.sync()
        assertTrue(onlineRes is Result.Success)

        val updatedRow = h.sheets.lastWrittenRows.first()
        val colP = updatedRow[SheetSchemaConstants.COL_INDEX_SUB_CALCULATED_NEXT_DUE]
        val expectedDec15Serial = DateSerialUtils.toDateSerial(LocalDate.of(2026, 12, 15))
        assertEquals("Offline payment must reach sheet upon sync with Dec 15 in Column P", expectedDec15Serial, colP)
    }

    @Test
    fun failedWriteThenRetry_retryDeliversColumnP() = runBlocking {
        val h = TestHarness(clock, testScope)
        val anchor = LocalDate.of(2026, 11, 15).toEpochDay()
        val sub = Subscription(
            id = "sub_retry",
            name = "Internet",
            amount = 999.0,
            frequency = SubscriptionFrequency.MONTHLY,
            anchorEpochDay = anchor,
            account = "SBI",
            active = true
        )
        h.subRepo!!.upsertSubscription(sub)
        h.cycleDao.insertIgnore(
            SubscriptionCycleEntity(
                id = "cyc_retry_1",
                subscriptionId = "sub_retry",
                dueEpochDay = anchor,
                state = SubscriptionCycleState.DUE.name,
                transactionId = null,
                remindCount = 0,
                updatedAt = clock.millis()
            )
        )

        // Mark paid
        h.subRepo!!.markCyclePaid("cyc_retry_1", "txn_retry_paid")

        // Sheet write fails once
        h.sheets.failWrites = true
        val syncFail = h.sync()
        assertTrue(syncFail is Result.Error)

        // Sheet write recovers
        h.sheets.failWrites = false

        // Retry sync
        val syncRetry = h.sync()
        assertTrue(syncRetry is Result.Success)

        val updatedRow = h.sheets.lastWrittenRows.first()
        val colP = updatedRow[SheetSchemaConstants.COL_INDEX_SUB_CALCULATED_NEXT_DUE]
        val expectedDec15Serial = DateSerialUtils.toDateSerial(LocalDate.of(2026, 12, 15))
        assertEquals("Column P must be written on retry", expectedDec15Serial, colP)
    }

    @Test
    fun workbookUpgrade_preservesGridRowCapacityAndAppendsColumnP() {
        // Old workbook has 1000 rows and 15 columns
        val existingRows = 1000
        val existingCols = 15
        val sheetId = 42

        val repairReqs = SheetProvisioner.buildSubscriptionsTitleRepairRequests(
            sheetId = sheetId,
            currentRowCount = existingRows,
            currentColumnCount = existingCols
        )

        // 1. Grid properties update request must preserve 1000 rows, never shrink to 500
        @Suppress("UNCHECKED_CAST")
        val gridPropUpdate = repairReqs.firstNotNullOf { it["updateSheetProperties"] as? Map<String, Any?> }
        @Suppress("UNCHECKED_CAST")
        val props = gridPropUpdate["properties"] as Map<String, Any?>
        @Suppress("UNCHECKED_CAST")
        val gridProps = props["gridProperties"] as Map<String, Any?>

        assertEquals("Must not shrink row count", 1000, gridProps["rowCount"])
        assertEquals("Must expand column count to 16", SheetSchemaConstants.SUBSCRIPTIONS_COLUMN_COUNT, gridProps["columnCount"])

        // 2. Column P (index 15) header is set
        @Suppress("UNCHECKED_CAST")
        val colPHeaderUpdate = repairReqs.mapNotNull { it["updateCells"] as? Map<String, Any?> }
            .first {
                val start = it["start"] as? Map<String, Any?>
                start?.get("columnIndex") == SheetSchemaConstants.COL_INDEX_SUB_CALCULATED_NEXT_DUE
            }
        @Suppress("UNCHECKED_CAST")
        val rows = colPHeaderUpdate["rows"] as List<Map<String, Any?>>
        @Suppress("UNCHECKED_CAST")
        val values = rows.first()["values"] as List<Map<String, Any?>>
        val colPHeader = values.first()
        @Suppress("UNCHECKED_CAST")
        val userVal = colPHeader["userEnteredValue"] as Map<String, Any?>
        assertEquals("Calculated Next Due", userVal["stringValue"])

        // 3. Column P (index 15) is hidden
        @Suppress("UNCHECKED_CAST")
        val hideCol = repairReqs.firstNotNullOf { it["updateDimensionProperties"] as? Map<String, Any?> }
        @Suppress("UNCHECKED_CAST")
        val range = hideCol["range"] as Map<String, Any?>
        assertEquals(SheetSchemaConstants.COL_INDEX_SUB_ID, range["startIndex"])
        assertEquals(SheetSchemaConstants.COL_INDEX_SUB_CALCULATED_NEXT_DUE + 1, range["endIndex"])
        @Suppress("UNCHECKED_CAST")
        val dimProps = hideCol["properties"] as Map<String, Any?>
        assertEquals(true, dimProps["hiddenByUser"])
    }
}
