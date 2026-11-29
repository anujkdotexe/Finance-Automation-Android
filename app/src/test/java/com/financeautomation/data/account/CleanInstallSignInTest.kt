package com.financeautomation.data.account

import com.financeautomation.data.remote.GoogleDriveClient
import com.financeautomation.data.remote.GoogleSheetsClient
import com.financeautomation.data.remote.TokenProvider
import com.financeautomation.data.remote.WorkbookResolver
import com.financeautomation.data.repository.TransactionRepositoryImpl
import com.financeautomation.domain.repository.PreferencesRepository
import com.financeautomation.service.worker.MonthlyRolloverWorker
import com.financeautomation.testutil.InMemoryInflowDao
import com.financeautomation.testutil.InMemoryLineageDao
import com.financeautomation.testutil.InMemoryPayableDao
import com.financeautomation.testutil.InMemoryQueueDao
import com.financeautomation.testutil.InMemoryTransactionDao
import com.financeautomation.testutil.createTestAccountingSyncExecutor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Test
import java.lang.reflect.Proxy
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * A clean install as it is before sign in: no account, no saved workbook, and Google refusing every request. The
 * real worker, repository and workbook finder run, and then the first sign in is judged on what they left behind.
 */
class CleanInstallSignInTest {

    @Test
    fun theMonthlyRunBeforeSignInLeavesNothingAndTheFirstSignInGoesStraightOn() = runBlocking {
        val refused = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
            Response.Builder()
                .request(chain.request()).protocol(Protocol.HTTP_1_1).code(401).message("Unauthorized")
                .body("""{"error":{"code":401,"message":"no credentials"}}""".toResponseBody("application/json".toMediaType()))
                .build()
        }).build()
        val noToken = object : TokenProvider {
            override fun getAccessToken(): String? = null
            override fun refreshAccessToken(): String? = null
        }
        @Suppress("UNCHECKED_CAST")
        val prefs = Proxy.newProxyInstance(
            PreferencesRepository::class.java.classLoader, arrayOf(PreferencesRepository::class.java)
        ) { _, method, _ ->
            when (method.name) {
                "getDefaultAccount" -> flowOf("Cash")
                "getDefaultAccountSync" -> "Cash"
                else -> null
            }
        } as PreferencesRepository
        val qDao = InMemoryQueueDao()
        val tDao = InMemoryTransactionDao()
        val lDao = InMemoryLineageDao()
        val sheets = GoogleSheetsClient(refused, noToken)
        val repo = TransactionRepositoryImpl(
            transactionDao = tDao,
            syncQueueDao = qDao,
            payableDao = InMemoryPayableDao(),
            inflowDao = InMemoryInflowDao(),
            lineageDao = lDao,
            googleSheetsClient = sheets,
            preferencesRepository = prefs,
            workbookResolver = WorkbookResolver(GoogleDriveClient(refused, noToken), sheets, prefs),
            accountingSyncExecutor = createTestAccountingSyncExecutor(
                sheetsClient = sheets, syncQueueDao = qDao, lineageDao = lDao, transactionDao = tDao
            ),
            ioDispatcher = Dispatchers.Unconfined
        )

        MonthlyRolloverWorker.executeRollover(
            ZonedDateTime.of(2026, 11, 29, 12, 0, 0, 0, ZoneId.of("Asia/Kolkata")),
            repo, { repo.syncPendingTransactions() }
        )

        assertEquals(emptyList<String>(), qDao.queue.values.map { it.operationType })
        val guard = AccountSwitchGuard(prefs, object : AccountDataStore {
            override suspend fun pendingCount() = RoomAccountDataStore.userEntries(qDao.queue.values.toList()).size
            override suspend fun hasLocalData() = pendingCount() > 0
            override suspend fun wipe() = error("a first sign in must not wipe")
        })
        assertEquals(SwitchDecision.PROCEED, guard.evaluate("new@example.com").decision)
    }
}
