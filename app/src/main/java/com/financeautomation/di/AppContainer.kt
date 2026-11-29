package com.financeautomation.di

import android.content.Context
import androidx.room.withTransaction
import com.financeautomation.data.local.ConfigSyncLocalGatewayImpl
import com.financeautomation.data.local.FinanceDatabase
import com.financeautomation.data.remote.AccountingSyncExecutor
import com.financeautomation.data.remote.ConfigSheetManager
import com.financeautomation.data.remote.ConfigSyncCoordinator
import com.financeautomation.data.remote.GoogleApiError
import com.financeautomation.data.remote.GoogleAuthTokenProvider
import com.financeautomation.data.remote.GoogleDriveClient
import com.financeautomation.data.remote.GoogleSheetsClient
import com.financeautomation.data.remote.ProfileAvatarManager
import com.financeautomation.data.remote.RawHttpErrorStore
import com.financeautomation.data.remote.TokenProvider
import com.financeautomation.data.remote.TokenRecoveryInterceptor
import com.financeautomation.data.remote.WorkbookResolver
import com.financeautomation.data.repository.AccountRepositoryImpl
import com.financeautomation.data.repository.CategoryRepositoryImpl
import com.financeautomation.data.repository.ConfigRepositoryImpl
import com.financeautomation.data.repository.BudgetRepositoryImpl
import com.financeautomation.data.repository.InflowRepositoryImpl
import com.financeautomation.data.repository.PeopleListRebuilder
import com.financeautomation.data.repository.PeopleRepositoryImpl
import com.financeautomation.data.repository.PreferencesRepositoryImpl
import com.financeautomation.data.repository.SubscriptionRepositoryImpl
import com.financeautomation.data.repository.TransactionRepositoryImpl
import com.financeautomation.data.local.entity.PendingCaptureEntity
import com.financeautomation.data.repository.TripTagRepositoryImpl
import com.financeautomation.data.local.dao.LineageDao
import com.financeautomation.data.local.dao.HandledNotificationDao
import com.financeautomation.data.local.dao.PendingCaptureDao
import com.financeautomation.presentation.overlay.OverlayController
import com.financeautomation.service.ForegroundWatcher
import com.financeautomation.domain.repository.AccountRepository
import com.financeautomation.domain.repository.CategoryRepository
import com.financeautomation.domain.repository.ConfigRepository
import com.financeautomation.domain.repository.ConfigSyncLocalGateway
import com.financeautomation.domain.repository.BudgetRepository
import com.financeautomation.domain.repository.InflowRepository
import com.financeautomation.domain.repository.PeopleRepository
import com.financeautomation.domain.repository.PreferencesRepository
import com.financeautomation.domain.repository.SubscriptionRepository
import com.financeautomation.domain.repository.TransactionRepository
import com.financeautomation.domain.repository.TripTagRepository
import com.financeautomation.domain.usecase.CalculateSplitUseCase
import com.financeautomation.domain.usecase.CarryForwardUseCase
import com.financeautomation.domain.usecase.GetOpenDebtsForPersonUseCase
import com.financeautomation.domain.usecase.LogExpenseUseCase
import com.financeautomation.domain.usecase.NettingUseCase
import com.financeautomation.domain.usecase.ParseNotificationUseCase
import com.financeautomation.domain.usecase.PredictCategoryUseCase
import com.financeautomation.domain.usecase.RegenerateDashboardUseCase
import com.financeautomation.domain.usecase.RepaymentWaterfallUseCase
import com.financeautomation.domain.usecase.SettlementWaterfallUseCase
import com.financeautomation.domain.usecase.SubscriptionActionUseCase
import com.financeautomation.domain.usecase.SubscriptionMatcher
import com.financeautomation.domain.usecase.SubscriptionScheduleUseCase
import com.financeautomation.domain.usecase.SyncConfigUseCase
import com.financeautomation.domain.usecase.SyncTransactionsUseCase
import com.financeautomation.domain.usecase.VoidTransactionUseCase
import com.financeautomation.domain.usecase.YearCloseUseCase
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * Manual Dependency Injection container providing application-scoped singletons
 * without reflection or runtime bytecode generation.
 */
interface AppContainer {
    val applicationContext: Context
    val ioDispatcher: CoroutineDispatcher
    val mainDispatcher: CoroutineDispatcher
    val defaultDispatcher: CoroutineDispatcher
    val tokenProvider: TokenProvider?
    val googleAuthTokenProvider: GoogleAuthTokenProvider
    val okHttpClient: OkHttpClient
    val databaseReady: Deferred<FinanceDatabase>
    suspend fun awaitDatabase(): FinanceDatabase
    val googleDriveClient: GoogleDriveClient
    val googleSheetsClient: GoogleSheetsClient
    val workbookResolver: WorkbookResolver
    val profileAvatarManager: ProfileAvatarManager
    val transactionRepository: TransactionRepository
    val preferencesRepository: PreferencesRepository
    val peopleRepository: PeopleRepository
    val accountRepository: AccountRepository
    val categoryRepository: CategoryRepository
    val tripTagRepository: TripTagRepository
    val configRepository: ConfigRepository
    val configSyncLocalGateway: ConfigSyncLocalGateway
    val configSyncCoordinator: ConfigSyncCoordinator
    val configSheetManager: ConfigSheetManager
    val parseNotificationUseCase: ParseNotificationUseCase
    val syncTransactionsUseCase: SyncTransactionsUseCase
    val syncConfigUseCase: SyncConfigUseCase
    val regenerateDashboardUseCase: RegenerateDashboardUseCase
    val calculateSplitUseCase: CalculateSplitUseCase
    val logExpenseUseCase: LogExpenseUseCase
    val predictCategoryUseCase: PredictCategoryUseCase
    val nettingUseCase: NettingUseCase
    val settlementWaterfallUseCase: SettlementWaterfallUseCase
    val repaymentWaterfallUseCase: RepaymentWaterfallUseCase
    val carryForwardUseCase: CarryForwardUseCase
    val voidTransactionUseCase: VoidTransactionUseCase
    val yearCloseUseCase: YearCloseUseCase
    val accountingSyncExecutor: AccountingSyncExecutor
    val foregroundWatcher: ForegroundWatcher
    val overlayController: OverlayController
    val peopleListRebuilder: PeopleListRebuilder
    val accountSwitchGuard: com.financeautomation.data.account.AccountSwitchGuard
    val getOpenDebtsForPersonUseCase: GetOpenDebtsForPersonUseCase
    val rawHttpErrorStore: com.financeautomation.data.remote.RawHttpErrorStore
    val connectivityObserver: com.financeautomation.core.utils.ConnectivityObserver
    val subscriptionRepository: SubscriptionRepository
    val subscriptionsSheetSyncCoordinator: com.financeautomation.data.remote.SubscriptionsSheetSyncCoordinator
    val tripsSheetSyncCoordinator: com.financeautomation.data.remote.TripsSheetSyncCoordinator
    val budgetRepository: BudgetRepository
    val appLockManager: com.financeautomation.domain.security.AppLockManager
    val privacySettings: com.financeautomation.domain.security.PrivacySettings

    /** Loads the saved lock and privacy settings once per process. Safe to call from every entry point. */
    suspend fun ensureAppLockStarted()
    val inflowRepository: InflowRepository
    val subscriptionScheduleUseCase: SubscriptionScheduleUseCase
    val subscriptionMatcher: SubscriptionMatcher
    val subscriptionActionUseCase: SubscriptionActionUseCase

    /**
     * Reusable single notification processing engine sharing a single processMutex.
     */
    suspend fun getNotificationProcessor(): com.financeautomation.service.NotificationProcessor
}

/**
 * Default implementation of [AppContainer] instantiated at application startup.
 */
class DefaultAppContainer(
    override val applicationContext: Context,
    providedTokenProvider: TokenProvider? = null,
    providedDatabaseReady: Deferred<FinanceDatabase>? = null
) : AppContainer {

    override val tokenProvider: TokenProvider = providedTokenProvider
        ?: GoogleAuthTokenProvider(applicationContext, emailProvider = { preferencesRepository.getGoogleAccountEmailSync() })

    override val googleAuthTokenProvider: GoogleAuthTokenProvider
        get() = (tokenProvider as? GoogleAuthTokenProvider) ?: GoogleAuthTokenProvider(applicationContext, emailProvider = { preferencesRepository.getGoogleAccountEmailSync() })

    override val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
    override val mainDispatcher: CoroutineDispatcher = Dispatchers.Main
    override val defaultDispatcher: CoroutineDispatcher = Dispatchers.Default

    override val connectivityObserver: com.financeautomation.core.utils.ConnectivityObserver by lazy {
        com.financeautomation.core.utils.ConnectivityObserver(applicationContext)
    }

    override val rawHttpErrorStore: RawHttpErrorStore by lazy {
        RawHttpErrorStore(applicationContext.filesDir)
    }

    init {
        GoogleApiError.rawHttpErrorStore = rawHttpErrorStore
    }

    /** One gate for the whole app: the rate-limit cooldown and the minimum interval between full ledger reads. */
    val sheetsReadGate: com.financeautomation.data.remote.SheetsReadGate = com.financeautomation.data.remote.SheetsReadGate()

    override val okHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .addInterceptor(TokenRecoveryInterceptor(tokenProvider))
            .addInterceptor(com.financeautomation.data.remote.RateLimitInterceptor(sheetsReadGate))
            .addInterceptor(com.financeautomation.data.remote.ResponseSizeLimitInterceptor())
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    override val databaseReady: Deferred<FinanceDatabase> = providedDatabaseReady
        ?: CoroutineScope(SupervisorJob() + Dispatchers.IO).async {
            FinanceDatabase.getInstance(applicationContext)
        }

    private val databaseProvider = com.financeautomation.data.local.RetriableProvider<FinanceDatabase> {
        // The first attempt reuses the pre-warm job. If that job failed, the failure is not remembered:
        // every later call opens the database again, so a transient Keystore problem heals without a restart.
        try {
            databaseReady.await()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            if (providedDatabaseReady != null) throw e
            FinanceDatabase.getInstanceAsync(applicationContext)
        }
    }

    override suspend fun awaitDatabase(): FinanceDatabase = databaseProvider.get()

    override val googleDriveClient: GoogleDriveClient by lazy {
        GoogleDriveClient(
            okHttpClient = okHttpClient,
            tokenProvider = tokenProvider
        )
    }

    override val googleSheetsClient: GoogleSheetsClient by lazy {
        GoogleSheetsClient(
            okHttpClient = okHttpClient,
            tokenProvider = tokenProvider
        )
    }

    override val profileAvatarManager: ProfileAvatarManager by lazy {
        ProfileAvatarManager(
            context = applicationContext,
            okHttpClient = okHttpClient,
            ioDispatcher = ioDispatcher
        )
    }

    override val preferencesRepository: PreferencesRepository by lazy {
        PreferencesRepositoryImpl(
            preferenceDaoProvider = { awaitDatabase().preferenceDao() },
            configSyncCoordinatorProvider = { configSyncCoordinator },
            ioDispatcher = ioDispatcher
        )
    }

    override val peopleRepository: PeopleRepository by lazy {
        PeopleRepositoryImpl(
            companionDaoProvider = { awaitDatabase().companionDao() },
            configSyncCoordinatorProvider = { configSyncCoordinator },
            localGatewayProvider = { configSyncLocalGateway },
            ioDispatcher = ioDispatcher,
            openBalanceChecker = { name ->
                val db = awaitDatabase()
                val transactions = db.transactionDao().getTransactionsFlow().first().map { it.toDomain() }
                val payables = db.payableDao().getPending().map {
                    com.financeautomation.domain.usecase.PersonBalance.OpenPayable(it.paidBy, it.amountIOwe)
                }
                com.financeautomation.domain.usecase.PersonBalance.hasOpenBalance(name, transactions, payables)
            }
        )
    }

    override val accountRepository: AccountRepository by lazy {
        AccountRepositoryImpl(
            accountDaoProvider = { awaitDatabase().accountDao() },
            configSyncCoordinatorProvider = { configSyncCoordinator },
            localGatewayProvider = { configSyncLocalGateway },
            transactionDaoProvider = { awaitDatabase().transactionDao() },
            ioDispatcher = ioDispatcher
        )
    }

    override val categoryRepository: CategoryRepository by lazy {
        CategoryRepositoryImpl(
            categoryDaoProvider = { awaitDatabase().categoryDao() },
            configSyncCoordinatorProvider = { configSyncCoordinator },
            localGatewayProvider = { configSyncLocalGateway },
            ioDispatcher = ioDispatcher
        )
    }

    override val tripTagRepository: TripTagRepository by lazy {
        TripTagRepositoryImpl(
            tripTagDaoProvider = { awaitDatabase().tripTagDao() },
            configSyncCoordinatorProvider = { configSyncCoordinator },
            localGatewayProvider = { configSyncLocalGateway },
            preferencesRepositoryProvider = { preferencesRepository },
            ioDispatcher = ioDispatcher
        )
    }

    override val configRepository: ConfigRepository by lazy {
        ConfigRepositoryImpl(
            googleSheetsClient = googleSheetsClient,
            ioDispatcher = ioDispatcher
        )
    }

    override val configSyncLocalGateway: ConfigSyncLocalGateway by lazy {
        ConfigSyncLocalGatewayImpl(
            dbProvider = { awaitDatabase() },
            ioDispatcher = ioDispatcher
        )
    }

    override val appLockManager: com.financeautomation.domain.security.AppLockManager by lazy {
        // Elapsed time since boot, so a changed device clock cannot shorten the lock timeout
        com.financeautomation.domain.security.AppLockManager(clock = android.os.SystemClock::elapsedRealtime)
    }

    override val privacySettings: com.financeautomation.domain.security.PrivacySettings by lazy {
        com.financeautomation.domain.security.PrivacySettings()
    }

    override suspend fun ensureAppLockStarted() {
        if (appLockManager.isStarted) return
        val prefs = preferencesRepository
        val lockOn = prefs.getAppLockEnabled()
        privacySettings.set(prefs.getHideRecentsPreview())
        privacySettings.setAppLockOn(lockOn)
        appLockManager.onColdStart(lockOn)
    }

    override val budgetRepository: BudgetRepository by lazy {
        BudgetRepositoryImpl(
            budgetDaoProvider = { awaitDatabase().budgetDao() },
            configSyncCoordinatorProvider = { configSyncCoordinator },
            ioDispatcher = ioDispatcher
        )
    }

    override val configSheetManager: ConfigSheetManager by lazy {
        ConfigSheetManager(
            googleSheetsClient = googleSheetsClient,
            okHttpClient = okHttpClient,
            tokenProvider = tokenProvider,
            ioDispatcher = ioDispatcher
        )
    }

    internal fun buildWorkbookResolver(
        drive: GoogleDriveClient = googleDriveClient,
        sheets: GoogleSheetsClient = googleSheetsClient,
        prefs: PreferencesRepository = preferencesRepository,
        accounts: AccountRepository = accountRepository,
        categories: CategoryRepository = categoryRepository,
        syncConfig: SyncConfigUseCase = syncConfigUseCase,
        regenDashboard: RegenerateDashboardUseCase = regenerateDashboardUseCase,
        txnRepoProvider: () -> TransactionRepository = { transactionRepository },
        dispatcher: CoroutineDispatcher = ioDispatcher
    ): WorkbookResolver {
        return WorkbookResolver(
            googleDriveClient = drive,
            googleSheetsClient = sheets,
            preferencesRepository = prefs,
            accountRepository = accounts,
            categoryRepository = categories,
            syncConfigUseCase = syncConfig,
            regenerateDashboardUseCase = regenDashboard,
            subscriptionsSheetSyncCoordinatorProvider = { subscriptionsSheetSyncCoordinator },
            tripsSheetSyncCoordinatorProvider = { tripsSheetSyncCoordinator },
            ioDispatcher = dispatcher,
            onWorkbookReplaced = { year, oldId, _ ->
                txnRepoProvider().requeueYearForNewWorkbook(year, oldId.takeIf { it.isNotBlank() })
            }
        )
    }

    override val workbookResolver: WorkbookResolver by lazy {
        buildWorkbookResolver()
    }

    override val transactionRepository: TransactionRepository by lazy {
        TransactionRepositoryImpl(
            transactionDaoProvider = { awaitDatabase().transactionDao() },
            syncQueueDaoProvider = { awaitDatabase().syncQueueDao() },
            payableDaoProvider = { awaitDatabase().payableDao() },
            lineageDaoProvider = { awaitDatabase().lineageDao() },
            inflowDaoProvider = { awaitDatabase().inflowDao() },
            databaseProvider = { awaitDatabase() },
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
            ioDispatcher = ioDispatcher,
            readGate = sheetsReadGate,
            modifiedTimeProvider = { id -> googleDriveClient.getModifiedTime(id) },
            subscriptionsSheetSyncCoordinatorProvider = { subscriptionsSheetSyncCoordinator },
            tripsSheetSyncCoordinatorProvider = { tripsSheetSyncCoordinator }
        ).also { impl ->
            // WorkManager keeps the retry alive across process death, unlike a plain coroutine
            impl.onTriggerSync = {
                com.financeautomation.service.worker.SyncTransactionsWorker.enqueueExpedited(applicationContext)
            }
            impl.onSyncCompleted = {
                com.financeautomation.service.MonthBurnWidgetProvider.requestUpdate(applicationContext)
            }
        }
    }

    override val inflowRepository: InflowRepository by lazy {
        InflowRepositoryImpl(
            inflowDaoProvider = { awaitDatabase().inflowDao() },
            ioDispatcher = ioDispatcher,
            syncQueueDaoProvider = { awaitDatabase().syncQueueDao() },
            transactionRunner = { block -> awaitDatabase().withTransaction { block() } },
            settledDebtsCheck = { id ->
                preferencesRepository.getPreference(com.financeautomation.data.repository.SettledInflowMarker.key(id)) == "1"
            }
        ).also { impl ->
            // WorkManager keeps the retry alive across process death, unlike a plain coroutine
            impl.onTriggerSync = {
                com.financeautomation.service.worker.SyncTransactionsWorker.enqueueExpedited(applicationContext)
            }
        }
    }

    override val subscriptionRepository: SubscriptionRepository by lazy {
        SubscriptionRepositoryImpl(
            subscriptionDaoProvider = { awaitDatabase().subscriptionDao() },
            cycleDaoProvider = { awaitDatabase().subscriptionCycleDao() },
            configSyncCoordinatorProvider = { configSyncCoordinator },
            localGatewayProvider = { configSyncLocalGateway },
            ioDispatcher = ioDispatcher
        )
    }

    override val subscriptionsSheetSyncCoordinator: com.financeautomation.data.remote.SubscriptionsSheetSyncCoordinator by lazy {
        com.financeautomation.data.remote.SubscriptionsSheetSyncCoordinator(
            googleSheetsClient = googleSheetsClient,
            subscriptionRepository = subscriptionRepository,
            preferencesRepository = preferencesRepository,
            accountRepository = accountRepository,
            syncConfigUseCase = syncConfigUseCase,
            ioDispatcher = ioDispatcher
        )
    }

    override val tripsSheetSyncCoordinator: com.financeautomation.data.remote.TripsSheetSyncCoordinator by lazy {
        com.financeautomation.data.remote.TripsSheetSyncCoordinator(
            googleSheetsClient = googleSheetsClient,
            tripTagRepository = tripTagRepository,
            preferencesRepository = preferencesRepository,
            transactionRepository = transactionRepository,
            syncConfigUseCase = syncConfigUseCase,
            ioDispatcher = ioDispatcher
        )
    }

    override val subscriptionScheduleUseCase: SubscriptionScheduleUseCase by lazy {
        SubscriptionScheduleUseCase()
    }

    override val subscriptionMatcher: SubscriptionMatcher by lazy {
        SubscriptionMatcher(subscriptionRepository)
    }

    override val subscriptionActionUseCase: SubscriptionActionUseCase by lazy {
        SubscriptionActionUseCase(
            repository = subscriptionRepository,
            logExpenseUseCase = logExpenseUseCase,
            createCapture = { sub, timestamp ->
                val capture = PendingCaptureEntity(
                    id = "cap_${java.util.UUID.randomUUID().toString().replace("-", "")}",
                    sourcePackage = "manual",
                    amount = null,
                    payee = sub.name,
                    inferredAccount = sub.account,
                    timestamp = timestamp,
                    kind = PendingCaptureEntity.KIND_DEBIT,
                    flags = PendingCaptureEntity.FLAG_NEEDS_AMOUNT + "," +
                        PendingCaptureEntity.FLAG_SUBSCRIPTION_PREFIX + sub.id,
                    state = PendingCaptureEntity.STATE_SHOWN,
                    notificationKey = null,
                    contentHash = null,
                    updatedAt = System.currentTimeMillis()
                )
                awaitDatabase().pendingCaptureDao().insert(capture)
                capture.id
            }
        )
    }

    override val parseNotificationUseCase: ParseNotificationUseCase by lazy {
        ParseNotificationUseCase(ownPackageName = applicationContext.packageName)
    }

    override val syncTransactionsUseCase: SyncTransactionsUseCase by lazy {
        SyncTransactionsUseCase(transactionRepository = transactionRepository)
    }

    override val syncConfigUseCase: SyncConfigUseCase by lazy {
        SyncConfigUseCase(
            configRepository = configRepository,
            localGateway = configSyncLocalGateway,
            preferencesRepository = preferencesRepository,
            legacyConfigGateway = configSheetManager,
            ioDispatcher = ioDispatcher
        )
    }

    override val configSyncCoordinator: ConfigSyncCoordinator by lazy {
        ConfigSyncCoordinator(
            syncConfigUseCase = syncConfigUseCase,
            syncQueueDaoProvider = { awaitDatabase().syncQueueDao() },
            localGateway = configSyncLocalGateway,
            applicationScope = CoroutineScope(SupervisorJob() + ioDispatcher),
            ioDispatcher = ioDispatcher,
            subscriptionsSheetSyncCoordinatorProvider = { subscriptionsSheetSyncCoordinator },
            tripsSheetSyncCoordinatorProvider = { tripsSheetSyncCoordinator },
            preferencesRepository = preferencesRepository
        ).also { coordinator ->
            coordinator.onTriggerQueueSync = {
                com.financeautomation.service.worker.SyncTransactionsWorker.enqueueExpedited(applicationContext)
            }
        }
    }

    override val regenerateDashboardUseCase: RegenerateDashboardUseCase by lazy {
        val gateway = com.financeautomation.data.remote.DashboardRemoteGatewayImpl(
            googleSheetsClient = googleSheetsClient,
            tokenProvider = tokenProvider,
            okHttpClient = okHttpClient,
            ioDispatcher = ioDispatcher
        )
        RegenerateDashboardUseCase(
            dashboardRemoteGateway = gateway,
            preferencesRepository = preferencesRepository,
            accountRepository = accountRepository,
            categoryRepository = categoryRepository,
            ioDispatcher = ioDispatcher
        )
    }

    override val calculateSplitUseCase: CalculateSplitUseCase by lazy {
        CalculateSplitUseCase()
    }

    override val logExpenseUseCase: LogExpenseUseCase by lazy {
        LogExpenseUseCase(
            transactionRepository = transactionRepository,
            calculateSplitUseCase = calculateSplitUseCase
        )
    }

    override val predictCategoryUseCase: PredictCategoryUseCase by lazy {
        PredictCategoryUseCase()
    }

    override val nettingUseCase: NettingUseCase by lazy {
        NettingUseCase()
    }

    override val settlementWaterfallUseCase: SettlementWaterfallUseCase by lazy {
        SettlementWaterfallUseCase()
    }

    override val repaymentWaterfallUseCase: RepaymentWaterfallUseCase by lazy {
        RepaymentWaterfallUseCase(nettingUseCase = nettingUseCase)
    }

    override val carryForwardUseCase: CarryForwardUseCase by lazy {
        CarryForwardUseCase()
    }

    override val voidTransactionUseCase: VoidTransactionUseCase by lazy {
        VoidTransactionUseCase()
    }

    override val yearCloseUseCase: YearCloseUseCase by lazy {
        YearCloseUseCase()
    }

    override val accountingSyncExecutor: AccountingSyncExecutor by lazy {
        AccountingSyncExecutor(
            googleSheetsClient = googleSheetsClient,
            googleDriveClient = googleDriveClient,
            syncQueueDaoProvider = { awaitDatabase().syncQueueDao() },
            lineageDaoProvider = { awaitDatabase().lineageDao() },
            transactionDaoProvider = { awaitDatabase().transactionDao() },
            inflowDaoProvider = { awaitDatabase().inflowDao() },
            payableDaoProvider = { awaitDatabase().payableDao() },
            accountsProvider = { accountRepository.getAllAccounts(includeArchived = false).map { it.name } },
            categoriesProvider = { categoryRepository.getAllCategories(includeArchived = false).map { it.name } },
            settlementWaterfallUseCase = settlementWaterfallUseCase,
            repaymentWaterfallUseCase = repaymentWaterfallUseCase,
            carryForwardUseCase = carryForwardUseCase,
            nettingUseCase = nettingUseCase,
            yearCloseUseCase = yearCloseUseCase,
            previousWorkbookIdProvider = { year ->
                val stored = preferencesRepository.getSpreadsheetIdForYearSync(year)
                if (!stored.isNullOrBlank()) {
                    stored
                } else {
                    // After a reinstall the id is unknown: find the workbook of that year on Drive and remember it
                    val lookup = googleDriveClient.findWorkbookForYear(year)
                    // A Drive error is raised so the queue item retries instead of failing as "not found"
                    if (lookup is com.financeautomation.core.model.Result.Error) throw lookup.exception
                    val found = (lookup as? com.financeautomation.core.model.Result.Success)?.data
                    if (!found.isNullOrBlank()) preferencesRepository.setSpreadsheetIdForYear(year, found)
                    found
                }
            },
            nextWorkbookIdProvider = { year ->
                val stored = preferencesRepository.getSpreadsheetIdForYearSync(year)
                if (!stored.isNullOrBlank()) {
                    stored
                } else {
                    val lookup = googleDriveClient.findWorkbookForYear(year)
                    if (lookup is com.financeautomation.core.model.Result.Error) throw lookup.exception
                    val found = (lookup as? com.financeautomation.core.model.Result.Success)?.data
                    if (!found.isNullOrBlank()) preferencesRepository.setSpreadsheetIdForYear(year, found)
                    found
                }
            }
        )
    }

    override val overlayController: OverlayController by lazy {
        OverlayController(
            context = applicationContext,
            transactionRepository = transactionRepository,
            peopleRepository = peopleRepository,
            categoryRepository = categoryRepository,
            accountRepository = accountRepository,
            tripTagRepository = tripTagRepository,
            pendingCaptureDaoProvider = { awaitDatabase().pendingCaptureDao() },
            syncQueueDaoProvider = { awaitDatabase().syncQueueDao() },
            categoryStatDaoProvider = { awaitDatabase().categoryStatDao() },
            predictCategoryUseCase = predictCategoryUseCase,
            getOpenDebtsForPersonUseCase = getOpenDebtsForPersonUseCase,
            payableDaoProvider = { awaitDatabase().payableDao() },
            ioDispatcher = ioDispatcher,
            mainDispatcher = mainDispatcher,
            isLocked = {
                ensureAppLockStarted()
                appLockManager.isLockedNow()
            },
            hidePreview = { privacySettings.secure.value },
            subscriptionRepository = subscriptionRepository,
            themeMode = preferencesRepository.getThemeMode()
        )
    }

    override val foregroundWatcher: ForegroundWatcher by lazy {
        ForegroundWatcher(
            context = applicationContext,
            pendingCaptureDaoProvider = { awaitDatabase().pendingCaptureDao() },
            transactionDaoProvider = { awaitDatabase().transactionDao() },
            categoryStatDaoProvider = { awaitDatabase().categoryStatDao() },
            categoryDaoProvider = { awaitDatabase().categoryDao() },
            syncQueueDaoProvider = { awaitDatabase().syncQueueDao() },
            transactionRunnerProvider = {
                val db = awaitDatabase()
                val runner: suspend (suspend () -> Unit) -> Unit = { block -> db.withTransaction { block() } }
                runner
            },
            predictCategoryUseCase = predictCategoryUseCase,
            overlayControllerProvider = { overlayController }
        )
    }

    override val accountSwitchGuard: com.financeautomation.data.account.AccountSwitchGuard by lazy {
        com.financeautomation.data.account.AccountSwitchGuard(
            preferences = preferencesRepository,
            store = com.financeautomation.data.account.RoomAccountDataStore(applicationContext.cacheDir) { awaitDatabase() },
            stopBackgroundWork = {
                // Nothing of the previous account may be pushed once the user confirmed the switch
                val wm = androidx.work.WorkManager.getInstance(applicationContext)
                wm.cancelUniqueWork(com.financeautomation.service.worker.SyncTransactionsWorker.WORK_NAME_EXPEDITED)
                wm.cancelUniqueWork(com.financeautomation.service.worker.SyncTransactionsWorker.WORK_NAME_PERIODIC)
                wm.cancelUniqueWork(com.financeautomation.service.worker.MonthlyRolloverWorker.WORK_NAME)
                wm.cancelUniqueWork(com.financeautomation.service.worker.MonthlyRolloverWorker.WORK_NAME_ONCE)
                wm.cancelUniqueWork(com.financeautomation.service.worker.SubscriptionReminderWorker.WORK_NAME)
                wm.cancelUniqueWork(com.financeautomation.service.worker.SubscriptionReminderWorker.WORK_NAME_ONCE)
            },
            startBackgroundWork = {
                com.financeautomation.service.worker.SyncTransactionsWorker.enqueuePeriodic(applicationContext)
                com.financeautomation.service.worker.MonthlyRolloverWorker.schedule(applicationContext)
                com.financeautomation.service.worker.SubscriptionReminderWorker.schedule(
                    applicationContext, preferencesRepository.getSubscriptionReminderTimeSync()
                )
            },
            afterSwitch = {
                // The widget and any posted notification still show the previous account's figures
                com.financeautomation.service.MonthBurnWidgetProvider.clearLastGood(applicationContext)
                com.financeautomation.service.MonthBurnWidgetProvider.requestUpdate(applicationContext)
                // Cancel only the app's finance notifications; the persistent capture-off alert stays
                val manager = androidx.core.app.NotificationManagerCompat.from(applicationContext)
                val nm = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as? android.app.NotificationManager
                val posted = nm?.activeNotifications?.map { it.id }.orEmpty()
                com.financeautomation.data.account.AccountNotifications
                    .idsToCancel(posted, keep = setOf(com.financeautomation.service.NotificationAccessAlertManager.NOTIFICATION_ID_CAPTURE_OFF))
                    .forEach { manager.cancel(it) }
            }
        )
    }

    override val peopleListRebuilder: PeopleListRebuilder by lazy {
        PeopleListRebuilder(
            preferencesRepository = preferencesRepository,
            googleSheetsClient = googleSheetsClient,
            peopleRepository = peopleRepository,
            ioDispatcher = ioDispatcher,
            readGate = sheetsReadGate
        )
    }

    override val getOpenDebtsForPersonUseCase: GetOpenDebtsForPersonUseCase by lazy {
        val gateway = com.financeautomation.data.remote.LedgerSnapshotGatewayImpl(
            googleSheetsClient = googleSheetsClient
        )
        GetOpenDebtsForPersonUseCase(
            preferencesRepository = preferencesRepository,
            ledgerSnapshotGateway = gateway,
            ioDispatcher = ioDispatcher
        )
    }

    @Volatile
    private var _notificationProcessor: com.financeautomation.service.NotificationProcessor? = null
    private val notificationProcessorMutex = Mutex()

    override suspend fun getNotificationProcessor(): com.financeautomation.service.NotificationProcessor {
        _notificationProcessor?.let { return it }
        return notificationProcessorMutex.withLock {
            _notificationProcessor ?: run {
                val db = awaitDatabase()
                val runner: suspend (suspend () -> Unit) -> Unit = { block ->
                    db.withTransaction { block() }
                }
                com.financeautomation.service.NotificationProcessor(
                    pendingCaptureDao = db.pendingCaptureDao(),
                    handledNotificationDao = db.handledNotificationDao(),
                    accountDao = db.accountDao(),
                    preferenceDao = db.preferenceDao(),
                    transactionDao = db.transactionDao(),
                    syncQueueDao = db.syncQueueDao(),
                    subscriptionMatcher = subscriptionMatcher,
                    parseUseCase = parseNotificationUseCase,
                    runInTransaction = runner,
                    ownPackageName = applicationContext.packageName
                ).also { _notificationProcessor = it }
            }
        }
    }
}

/**
 * Factory function to construct an [AppContainer] instance.
 */
fun AppContainer(
    applicationContext: Context,
    tokenProvider: TokenProvider? = null
): AppContainer = DefaultAppContainer(applicationContext, tokenProvider)
