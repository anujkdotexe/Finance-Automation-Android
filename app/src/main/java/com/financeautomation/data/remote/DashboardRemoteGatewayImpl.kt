package com.financeautomation.data.remote

import com.financeautomation.core.constants.SheetSchemaConstants
import com.financeautomation.core.model.Result
import com.financeautomation.core.utils.Diagnostics
import com.financeautomation.domain.model.Category
import com.financeautomation.domain.repository.DashboardRemoteGateway
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request

class DashboardRemoteGatewayImpl(
    private val googleSheetsClient: GoogleSheetsClient,
    private val tokenProvider: TokenProvider? = null,
    private val okHttpClient: OkHttpClient? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) : DashboardRemoteGateway {

    private val json = Json { ignoreUnknownKeys = true }

    override suspend fun regenerateDashboard(
        spreadsheetId: String,
        categories: List<Category>
    ): Result<Unit> = withContext(ioDispatcher) {
        try {
            val sheetProperties = fetchSheetProperties(spreadsheetId)
                ?: return@withContext Result.Error(
                    IllegalStateException("Failed to fetch sheet properties for spreadsheet ${com.financeautomation.core.utils.PrivacyScrubber.scrub(spreadsheetId)}")
                )
            val dashboardSheetId = sheetProperties["Dashboard"]
                ?: return@withContext Result.Error(
                    IllegalStateException("Dashboard tab not found in spreadsheet ${com.financeautomation.core.utils.PrivacyScrubber.scrub(spreadsheetId)}")
                )

            val resolvedYear = DashboardFormulaBuilder.extractWorkbookYear(sheetProperties.keys)

            val columnsReady = ensureSubscriptionColumns(spreadsheetId, sheetProperties)
            if (columnsReady is Result.Error) return@withContext columnsReady

            // Read existing Insights table rows (U65:U) to clear old rows without touching unowned rows.
            // Find the app's own refunds row label in column U and clear no further than the old position of that row.
            // If it is not found, clear only the current extent. Never use the last non empty cell as the limit.
            val rangeRes = googleSheetsClient.getRangeValues(spreadsheetId, "Dashboard!U65:U")
            val rows = (rangeRes as? Result.Success)?.data ?: emptyList()
            val refundRowIndex = rows.indexOfFirst { row ->
                row.firstOrNull()?.toString()?.trim() == SheetProvisioner.REFUNDS_ROW_LABEL
            }
            val prevEndRow = if (refundRowIndex >= 0) {
                65 + refundRowIndex
            } else {
                null
            }

            val dashboardRequests = DashboardFormulaBuilder.buildDashboardFormulaRequests(
                dashboardSheetId = dashboardSheetId,
                categories = categories,
                year = resolvedYear,
                previousInsightsEndRow = prevEndRow
            )

            if (dashboardRequests.isNotEmpty()) {
                val written = googleSheetsClient.batchUpdate(spreadsheetId, dashboardRequests)
                if (written is Result.Error) return@withContext written
            }

            refreshTripFormulas(spreadsheetId, sheetProperties, resolvedYear)
        } catch (e: Exception) {
            Result.Error(e)
        }
    }

    /**
     * The Dashboard reads the last Subscriptions column. A formula written while that column does not exist yet is
     * moved one column along by Google when the tab grows, so the tab has to grow first.
     */
    private suspend fun ensureSubscriptionColumns(
        spreadsheetId: String,
        sheetProperties: Map<String, Int>
    ): Result<Unit> {
        if (SheetSchemaConstants.SUBSCRIPTIONS_TAB_NAME !in sheetProperties) return Result.Success(Unit)
        if (!subscriptionTabIsNarrow(spreadsheetId)) return Result.Success(Unit)
        val ensured = googleSheetsClient.ensureSubscriptionsTabExists(spreadsheetId)
        if (ensured is Result.Error) return Result.Error(ensured.exception)
        return if (subscriptionTabIsNarrow(spreadsheetId)) {
            Result.Error(IllegalStateException("The Subscriptions tab could not be widened yet"))
        } else {
            Result.Success(Unit)
        }
    }

    private suspend fun subscriptionTabIsNarrow(spreadsheetId: String): Boolean {
        val tabs = googleSheetsClient.getSheetTabsDetailed(spreadsheetId) as? Result.Success ?: return false
        val columns = tabs.data[SheetSchemaConstants.SUBSCRIPTIONS_TAB_NAME]?.columnCount ?: return false
        return columns < SheetSchemaConstants.SUBSCRIPTIONS_COLUMN_COUNT
    }

    /**
     * Gives the trip rows the sheet already holds the current formulas. Only the formula columns are written, row by
     * row where each trip is now, so a trip this device has not pulled keeps its name, dates and status.
     */
    private suspend fun refreshTripFormulas(
        spreadsheetId: String,
        sheetProperties: Map<String, Int>,
        year: Int
    ): Result<Unit> {
        val tripsSheetId = sheetProperties[SheetSchemaConstants.TRIPS_TAB_NAME] ?: return Result.Success(Unit)
        val read = googleSheetsClient.readTripsTab(spreadsheetId)
        if (read is Result.Error) return Result.Error(read.exception)
        val requests = (read as Result.Success).data.map { trip ->
            SheetProvisioner.buildTripFormulaRequest(tripsSheetId, trip.rowNumber, year)
        }
        return if (requests.isEmpty()) Result.Success(Unit) else googleSheetsClient.batchUpdate(spreadsheetId, requests)
    }

    private fun fetchSheetProperties(spreadsheetId: String): Map<String, Int>? {
        val client = okHttpClient ?: return null
        val url = "https://sheets.googleapis.com/v4/spreadsheets/$spreadsheetId?fields=sheets(properties(sheetId%2Ctitle))"
        val requestBuilder = Request.Builder().url(url)
        val token = tokenProvider?.getAccessToken()
        if (!token.isNullOrBlank()) {
            requestBuilder.header("Authorization", "Bearer $token")
        }

        return try {
            client.newCall(requestBuilder.build()).execute().use { response ->
                if (!response.isSuccessful) {
                    Diagnostics.record("DashboardRemoteGatewayImpl", "fetchSheetProperties failed: HTTP ${response.code}")
                    return null
                }
                val bodyString = response.body?.string().orEmpty()
                val parsed = json.parseToJsonElement(bodyString).jsonObject
                val sheets = parsed["sheets"]?.jsonArray.orEmpty()
                val result = mutableMapOf<String, Int>()
                for (sheet in sheets) {
                    val props = sheet.jsonObject["properties"]?.jsonObject ?: continue
                    val title = props["title"]?.jsonPrimitive?.content ?: continue
                    val id = props["sheetId"]?.jsonPrimitive?.content?.toIntOrNull() ?: continue
                    result[title] = id
                }
                result
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Diagnostics.record("DashboardRemoteGatewayImpl", "${e.javaClass.simpleName}: fetchSheetProperties failed")
            null
        }
    }
}
