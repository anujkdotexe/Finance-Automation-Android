package com.financeautomation.data.remote

import com.financeautomation.core.model.Result
import com.financeautomation.domain.model.Category
import com.financeautomation.domain.repository.AccountRepository
import com.financeautomation.domain.repository.CategoryRepository
import com.financeautomation.domain.repository.ConfigRepository
import com.financeautomation.domain.repository.ConfigSyncLocalGateway
import com.financeautomation.domain.repository.PreferencesRepository
import com.financeautomation.domain.usecase.RegenerateDashboardUseCase
import com.financeautomation.domain.usecase.SyncConfigUseCase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

class DashboardUpgradePrerequisitesTest {

    private val zone = ZoneId.of("Asia/Kolkata")

    private class MovableClock(var now: Instant, private val zoneId: ZoneId) : Clock() {
        override fun getZone(): ZoneId = zoneId
        override fun withZone(zone: ZoneId): Clock = MovableClock(now, zone)
        override fun instant(): Instant = now
    }

    @Test
    fun dashboardUpgrade_requiresSuccessfulConfigPull_failedPullRetriesLaterAndWritesNothing() = runBlocking {
        val clock = MovableClock(Instant.parse("2026-11-20T06:00:00Z"), zone)
        val posts = mutableListOf<String>()
        var pullShouldFail = true

        val http = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
            val request = chain.request()
            val url = request.url.toString()
            if (request.method == "GET" && url.contains("/values/")) {
                val body = """{"values":[["Goa","46300","","Active"]]}"""
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body(body.toResponseBody("application/json".toMediaType())).build()
            } else if (request.method == "GET") {
                val body = """{"sheets":[{"properties":{"sheetId":7,"title":"Dashboard"}},{"properties":{"sheetId":8,"title":"Nov26"}}]}"""
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body(body.toResponseBody("application/json".toMediaType())).build()
            } else {
                val buffer = Buffer()
                request.body?.writeTo(buffer)
                posts.add(buffer.readUtf8())
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body("""{"replies":[]}""".toResponseBody("application/json".toMediaType())).build()
            }
        }).build()

        val tokens = object : TokenProvider {
            override fun getAccessToken(): String = "test_token"
            override fun refreshAccessToken(): String = "test_token"
        }

        val preferences = mutableMapOf<String, String?>(
            PreferencesRepository.keyLastWorkbookVerifiedDate(2026) to LocalDate.now(clock).toString(),
            "spreadsheet_id" to "test_sheet_id",
            "spreadsheet_id_2026" to "test_sheet_id"
        )

        @Suppress("UNCHECKED_CAST")
        val prefs = Proxy.newProxyInstance(
            PreferencesRepository::class.java.classLoader, arrayOf(PreferencesRepository::class.java)
        ) { _, method, args ->
            when (method.name) {
                "getPreference" -> preferences[args!![0] as String]
                "setPreference" -> { preferences[args!![0] as String] = args[1] as String?; null }
                "getSpreadsheetIdForYearSync", "getSpreadsheetIdSync" -> "test_sheet_id"
                else -> null
            }
        } as PreferencesRepository

        @Suppress("UNCHECKED_CAST")
        val categories = Proxy.newProxyInstance(
            CategoryRepository::class.java.classLoader, arrayOf(CategoryRepository::class.java)
        ) { _, method, _ ->
            if (method.name == "getAllCategories") listOf(Category(id = "c1", name = "Groceries")) else null
        } as CategoryRepository

        @Suppress("UNCHECKED_CAST")
        val accounts = Proxy.newProxyInstance(
            AccountRepository::class.java.classLoader, arrayOf(AccountRepository::class.java)
        ) { _, _, _ -> null } as AccountRepository

        @Suppress("UNCHECKED_CAST")
        val configRepo = Proxy.newProxyInstance(
            ConfigRepository::class.java.classLoader, arrayOf(ConfigRepository::class.java)
        ) { _, method, _ ->
            if (method.name == "readAll") {
                if (pullShouldFail) Result.Error(java.io.IOException("Network timeout reading config"))
                else Result.Success(listOf(com.financeautomation.domain.model.ConfigRow(
                    type = com.financeautomation.core.constants.ConfigConstants.TYPE_CATEGORY,
                    key = "c1",
                    values = listOf("Groceries"),
                    updatedAt = Instant.now()
                )))
            } else null
        } as ConfigRepository

        @Suppress("UNCHECKED_CAST")
        val localGateway = Proxy.newProxyInstance(
            ConfigSyncLocalGateway::class.java.classLoader, arrayOf(ConfigSyncLocalGateway::class.java)
        ) { _, _, _ -> null } as ConfigSyncLocalGateway

        val syncConfigUseCase = SyncConfigUseCase(
            configRepository = configRepo,
            localGateway = localGateway,
            preferencesRepository = prefs,
            ioDispatcher = Dispatchers.Unconfined
        )

        val sheets = GoogleSheetsClient(http, tokens)
        val gateway = DashboardRemoteGatewayImpl(sheets, tokens, http, Dispatchers.Unconfined)
        val regenerateUseCase = RegenerateDashboardUseCase(gateway, prefs, accounts, categories, Dispatchers.Unconfined)

        val resolver = WorkbookResolver(
            googleDriveClient = GoogleDriveClient(http, tokens),
            googleSheetsClient = sheets,
            preferencesRepository = prefs,
            syncConfigUseCase = syncConfigUseCase,
            regenerateDashboardUseCase = regenerateUseCase,
            ioDispatcher = Dispatchers.Unconfined,
            clock = clock
        )

        // Path: Daily verified path (lastWorkbookVerifiedDate == today).
        // 1. Initial attempt: Config pull fails!
        val res1 = resolver.resolveForYear(2026)
        assertTrue(res1 is Result.Success)
        // Must write NOTHING because Config pull failed
        assertEquals("When config pull fails, dashboard upgrade writes nothing", 0, posts.size)

        // 2. Later retry: Config pull now succeeds!
        pullShouldFail = false
        val res2 = resolver.resolveForYear(2026)
        assertTrue(res2 is Result.Success)
        // Now upgrade runs and writes the dashboard
        assertTrue("When config pull succeeds, dashboard upgrade writes the dashboard", posts.isNotEmpty())
    }

    @Test
    fun dashboardUpgrade_clearsOldInsightsRowsWhenFewerCategoriesWithoutTouchingUnownedRows() {
        val sheetId = 7
        val year = 2026

        // Case A: Previously had 15 categories on the sheet (rows up to 81 were occupied).
        // Now only 8 categories are active.
        val fewerCategories = listOf("Groceries", "Dining", "Utilities", "Fuel", "Health", "Shopping", "Entertainment", "Other")
        val previousEndRow = 81 // index up to which previous Insights reached

        val requests = SheetProvisioner.buildInsightsBandRequests(
            dashboardSheetId = sheetId,
            displayCategories = fewerCategories,
            year = year,
            previousInsightsEndRow = previousEndRow
        )

        val clearRequest = requests.first {
            val r = (it["updateCells"] as? Map<*, *>)?.get("range") as? Map<*, *>
            r?.get("startColumnIndex") == 20 && r?.get("endColumnIndex") == 22
        }
        val updateCells = clearRequest["updateCells"] as Map<*, *>
        val range = updateCells["range"] as Map<*, *>

        val startRow = range["startRowIndex"] as Int
        val endRow = range["endRowIndex"] as Int
        val startCol = range["startColumnIndex"] as Int
        val endCol = range["endColumnIndex"] as Int

        assertEquals(64, startRow)
        assertEquals("Must clear old rows up to previousEndRow (81)", 81, endRow)
        assertEquals(20, startCol)
        assertEquals(22, endCol)

        // Verify that row 82 or arbitrary row 90 is NEVER touched!
        assertTrue("Must not touch row 82+", endRow <= 81)
        assertFalse("Must never blindly clear up to row 90", endRow >= 90)

        // Case B: No previous end row specified (fresh or fewer categories than min).
        val requestsDefault = SheetProvisioner.buildInsightsBandRequests(
            dashboardSheetId = sheetId,
            displayCategories = fewerCategories,
            year = year,
            previousInsightsEndRow = null
        )
        val clearRequestDefault = requestsDefault.first {
            val r = (it["updateCells"] as? Map<*, *>)?.get("range") as? Map<*, *>
            r?.get("startColumnIndex") == 20 && r?.get("endColumnIndex") == 22
        }
        val rangeDefault = (clearRequestDefault["updateCells"] as Map<*, *>)["range"] as Map<*, *>
        val endRowDefault = rangeDefault["endRowIndex"] as Int

        // For 8 categories (insightsCount = 9), maxOf(10, 9) = 10, refundsSliceRowNum = 65 + 10 + 1 = 76
        assertEquals("Without previous end row, only clears up to current refunds slice row (76)", 76, endRowDefault)
        assertTrue("Must never touch beyond current refunds row", endRowDefault < 80)
    }

    @Test
    fun dashboardGateway_clearsOnlyOwnedInsightsRowsUpToRefundsRowAndNeverTouchesUserCellsBelow() = runBlocking {
        val posts = mutableListOf<String>()
        // Mock U65:U values:
        // 15 old categories (rows 65..79), Trips (row 80), Refunds (not charted) (row 81, 0-based idx 16),
        // followed by blank rows and then a user note at row 150 (0-based idx 85)
        val u65Values = mutableListOf<List<String>>()
        for (i in 1..15) {
            u65Values.add(listOf("Cat$i"))
        }
        u65Values.add(listOf("Trips"))
        u65Values.add(listOf(SheetProvisioner.REFUNDS_ROW_LABEL)) // index 16 -> row 65 + 16 = 81
        for (i in 18..84) {
            u65Values.add(emptyList())
        }
        u65Values.add(listOf("User Note far below")) // index 85 -> row 65 + 85 = 150

        val u65JsonValues = u65Values.joinToString(",") { row ->
            if (row.isEmpty()) "[]" else "[\"${row[0]}\"]"
        }

        val http = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
            val request = chain.request()
            val url = request.url.toString()
            val responseBody = if (request.method == "GET" && url.contains("/values/") && url.contains("U65")) {
                """{"range":"Dashboard!U65:U","majorDimension":"ROWS","values":[$u65JsonValues]}"""
            } else if (request.method == "GET" && url.contains("/values/")) {
                """{"values":[]}"""
            } else if (request.method == "GET") {
                """{"sheets":[{"properties":{"sheetId":7,"title":"Dashboard"}},{"properties":{"sheetId":8,"title":"Nov26"}}]}"""
            } else if (request.method == "POST") {
                val buffer = Buffer()
                request.body?.writeTo(buffer)
                posts.add(buffer.readUtf8())
                """{"replies":[]}"""
            } else {
                """{}"""
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(responseBody.toResponseBody("application/json".toMediaType())).build()
        }).build()

        val tokens = object : TokenProvider {
            override fun getAccessToken(): String = "test_token"
            override fun refreshAccessToken(): String = "test_token"
        }
        val sheets = GoogleSheetsClient(http, tokens)
        val gateway = DashboardRemoteGatewayImpl(sheets, tokens, http, Dispatchers.Unconfined)

        val newCategories = listOf(
            Category(id = "c1", name = "Groceries"),
            Category(id = "c2", name = "Dining"),
            Category(id = "c3", name = "Fuel")
        )

        val result = gateway.regenerateDashboard("test_sheet_id", newCategories)
        if (result is Result.Error) throw result.exception
        assertTrue("regenerateDashboard should succeed", result is Result.Success)
        assertTrue("Batch update must be posted", posts.isNotEmpty())

        val postJson = Json.parseToJsonElement(posts.first()).jsonObject
        val requests = postJson["requests"]!!.jsonArray.map { it.jsonObject }

        // Find updateCells that clears the Insights band (cols 20..22)
        val clearRequests = requests.filter { req ->
            val update = req["updateCells"]?.jsonObject ?: return@filter false
            val range = update["range"]?.jsonObject ?: return@filter false
            range["startColumnIndex"]?.jsonPrimitive?.int == 20 &&
                range["endColumnIndex"]?.jsonPrimitive?.int == 22 &&
                range["startRowIndex"]?.jsonPrimitive?.int == 64
        }
        assertEquals("Must have exactly one Insights clear request", 1, clearRequests.size)

        val clearRange = clearRequests.first()["updateCells"]!!.jsonObject["range"]!!.jsonObject
        val startRowIndex = clearRange["startRowIndex"]!!.jsonPrimitive.int
        val endRowIndex = clearRange["endRowIndex"]!!.jsonPrimitive.int

        assertEquals("Starts at row 65 (0-based 64)", 64, startRowIndex)
        // (a) A longer old list is cleared up to the old refunds row (row 81)
        assertEquals("Must clear up to previous refunds row at row 81", 81, endRowIndex)

        // (b) A user cell far below the table (row 150) is outside EVERY clear range
        assertTrue("Must never clear down to row 150 where user note lives", endRowIndex < 150)
        requests.forEach { req ->
            val update = req["updateCells"]?.jsonObject ?: return@forEach
            val range = update["range"]?.jsonObject ?: return@forEach
            val end = range["endRowIndex"]?.jsonPrimitive?.int ?: 0
            assertTrue("No request should clear down to row 150", end < 150)
        }
    }
}
