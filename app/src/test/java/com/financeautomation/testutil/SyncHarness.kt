package com.financeautomation.testutil

import com.financeautomation.core.model.ReviewState
import com.financeautomation.core.model.SyncState
import com.financeautomation.core.model.TransactionStatus
import com.financeautomation.data.remote.GoogleSheetsClient
import com.financeautomation.data.remote.WorkbookResolver
import com.financeautomation.data.repository.TransactionRepositoryImpl
import com.financeautomation.domain.model.Transaction
import com.financeautomation.domain.repository.PreferencesRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import java.lang.reflect.Proxy

/**
 * A real [TransactionRepositoryImpl] over in-memory tables and a [ScriptedSheetsServer]. Nothing here accepts every
 * call: the server can fail a chosen request, and the tables behave like the Room queries.
 */
class SyncHarness(
    tabs: List<String> = listOf(ScriptedSheetsServer.currentTab()),
    resolverFactory: ((PreferencesRepository, GoogleSheetsClient) -> WorkbookResolver)? = null,
    cycleDao: com.financeautomation.data.local.dao.SubscriptionCycleDao? = null
) {
    val tDao = InMemoryTransactionDao()
    val qDao = InMemoryQueueDao()
    val iDao = InMemoryInflowDao()
    val lDao = InMemoryLineageDao()
    val pDao = InMemoryPayableDao()
    /** Test clock shared by the repository and the read gate; move it to test intervals and cooldowns. */
    var now = System.currentTimeMillis()
    val gate = com.financeautomation.data.remote.SheetsReadGate { now }
    /** Drive modified time returned to the repository; null means the provider is not installed. */
    var modifiedTime: String? = null
    /** When set, the Drive check fails with this instead. */
    var modifiedTimeFailure: Throwable? = null
    val server = ScriptedSheetsServer(tabs, gate)
    val sheets = server.client()
    var syncRequests = 0
    val preferences = mutableMapOf<String, String?>()
    var googleEmail: String? = "me@example.com"

    @Suppress("UNCHECKED_CAST")
    val prefs: PreferencesRepository = Proxy.newProxyInstance(
        PreferencesRepository::class.java.classLoader,
        arrayOf(PreferencesRepository::class.java)
    ) { _, method, args ->
        when {
            method.name == "getGoogleAccountEmailSync" -> googleEmail
            method.name == "setGoogleAccountEmail" -> { googleEmail = args!![0] as String?; null }
            method.name == "getPreference" -> preferences[args!![0] as String]
            method.name == "setPreference" -> { preferences[args!![0] as String] = args[1] as String?; null }
            method.name == "clearKeysWithPrefix" -> {
                val prefix = args!![0] as String
                preferences.keys.filter { it.startsWith(prefix) }.toList().forEach { preferences.remove(it) }
                null
            }
            method.name == "getWorkbookReplacedNoticePending" -> flowOf(preferences[PreferencesRepository.KEY_WORKBOOK_REPLACED_NOTICE_PENDING] == "true")
            method.name == "getAppLockEnabled" || method.name == "getHideRecentsPreview" -> false
            method.name == "getDeveloperMode" -> flowOf(false)
            method.name == "getThemeMode" -> flowOf(com.financeautomation.domain.model.ThemeMode.SYSTEM)
            method.name == "getSettleDelaySeconds" -> flowOf(60)
            method.name == "getDefaultAccount" -> flowOf(preferences[PreferencesRepository.KEY_DEFAULT_ACCOUNT] ?: "Other")
            method.name == "getDefaultAccountSync" -> preferences[PreferencesRepository.KEY_DEFAULT_ACCOUNT] ?: "Other"
            method.name == "setDefaultAccount" -> { preferences[PreferencesRepository.KEY_DEFAULT_ACCOUNT] = args!![0] as String; null }
            method.name == "isOnboardingAccountsSeen" -> preferences[PreferencesRepository.KEY_ONBOARDING_ACCOUNTS_SEEN] == "true"
            method.name == "setOnboardingAccountsSeen" -> { preferences[PreferencesRepository.KEY_ONBOARDING_ACCOUNTS_SEEN] = (args!![0] as Boolean).toString(); null }
            method.name == "getSubscriptionReminderTime" -> flowOf("21:00")
            method.name == "getLastSyncTimestampSync" -> preferences["last_sync_timestamp"]?.toLongOrNull()
            method.name == "setLastSyncTimestamp" -> { preferences["last_sync_timestamp"] = (args!![0] as Long).toString(); null }
            method.name == "getSpreadsheetIdSync" || method.name == "getSpreadsheetIdForYearSync" -> "test_sheet_id"
            Flow::class.java.isAssignableFrom(method.returnType) -> flowOf<Any?>(null)
            method.returnType == java.lang.Boolean.TYPE -> false
            method.returnType == java.lang.Integer.TYPE -> 0
            else -> null
        }
    } as PreferencesRepository

    val workbookResolver: WorkbookResolver? = resolverFactory?.invoke(prefs, sheets)

    val repo = TransactionRepositoryImpl(
        transactionDao = tDao,
        syncQueueDao = qDao,
        payableDao = pDao,
        inflowDao = iDao,
        lineageDao = lDao,
        googleSheetsClient = sheets,
        preferencesRepository = prefs,
        workbookResolver = workbookResolver,
        accountingSyncExecutor = createTestAccountingSyncExecutor(
            sheetsClient = sheets, syncQueueDao = qDao, lineageDao = lDao, transactionDao = tDao
        ),
        onTriggerSync = { syncRequests++ },
        ioDispatcher = Dispatchers.Unconfined,
        readGate = gate,
        modifiedTimeProvider = { _ -> modifiedTimeFailure?.let { com.financeautomation.core.model.Result.Error(it) } ?: modifiedTime?.let { com.financeautomation.core.model.Result.Success<String?>(it) } ?: com.financeautomation.core.model.Result.Success<String?>(null) },
        clock = { now },
        subscriptionCycleDao = cycleDao
    )

    fun expense(id: String, merchant: String = "Tea", amount: Double = 40.0, ageMillis: Long = 60_000L) = Transaction(
        id = id,
        timestamp = now - ageMillis,
        dateSerial = 46000,
        timeSerial = 0.5,
        account = "SBI",
        merchant = merchant,
        tripTag = "",
        category = "Food & Drink",
        totalAmount = amount,
        companions = "Personal",
        myShare = amount,
        owedToMe = 0.0,
        status = TransactionStatus.PERSONAL,
        sourcePackage = "manual",
        reviewState = ReviewState.CONFIRMED,
        syncState = SyncState.PENDING,
        sheetRowIndex = null,
        isPossibleDuplicate = false
    )

    companion object {
        /** A Google style error body, as the Sheets API sends it. */
        fun errorBody(code: Int, reason: String, message: String = "error"): String =
            """{"error":{"code":$code,"message":"$message","errors":[{"reason":"$reason","message":"$message"}],"status":"X"}}"""
    }
}
