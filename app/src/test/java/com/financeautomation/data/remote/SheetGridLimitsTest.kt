package com.financeautomation.data.remote

import com.financeautomation.core.constants.SheetSchemaConstants
import com.financeautomation.core.model.Result
import com.financeautomation.domain.model.Subscription
import com.financeautomation.domain.model.SubscriptionFrequency
import com.financeautomation.testutil.GridLimitSheetsServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * The real client against a server that refuses ranges outside a tab, as Google does. Each case failed or was only
 * partly applied while the row limit was passed as the first formatted row.
 */
class SheetGridLimitsTest {

    private val clock = Clock.fixed(Instant.parse("2026-11-28T06:00:00Z"), ZoneId.of("Asia/Kolkata"))
    private val server = GridLimitSheetsServer(clock)
    private val sheet = "test_sheet_id"
    private val nextDueColumn = SheetSchemaConstants.COL_INDEX_SUB_CALCULATED_NEXT_DUE

    private val subscription = Subscription(
        id = "sub_test",
        name = "Test plan",
        amount = 100.0,
        frequency = SubscriptionFrequency.MONTHLY,
        anchorEpochDay = LocalDate.of(2026, 11, 22).toEpochDay(),
        account = "Cash",
        createdAt = 0L
    )

    private suspend fun writeSubscription() = server.client().writeSubscriptionsTab(
        sheet,
        listOf(subscription),
        listOf("Cash"),
        2026,
        mapOf(subscription.id to LocalDate.of(2026, 12, 22).toEpochDay())
    )

    /** First and last formatted row of every number format sent to [title], by first column. */
    private fun numberFormatRows(title: String): Map<Int, Pair<Int, Int>> {
        val id = server.tab(title)!!.id
        return server.accepted.mapNotNull { it["repeatCell"] as? JsonObject }
            .filter { it.toString().contains("numberFormat") }
            .map { it["range"]!!.jsonObject }
            .filter { it["sheetId"]!!.jsonPrimitive.content.toInt() == id }
            .associate { range ->
                fun value(key: String) = range[key]!!.jsonPrimitive.content.toInt()
                value("startColumnIndex") to (value("startRowIndex") to value("endRowIndex"))
            }
    }

    @Test
    fun olderSubscriptionsTabGainsTheNextDueColumn() = runBlocking {
        server.addTab(SheetSchemaConstants.SUBSCRIPTIONS_TAB_NAME, rows = 500, columns = 15)

        val result = writeSubscription()

        assertEquals(emptyList<String>(), server.rejected)
        assertTrue("write failed: $result", result is Result.Success)
        assertEquals(16, server.tab(SheetSchemaConstants.SUBSCRIPTIONS_TAB_NAME)!!.columns)
        assertEquals(3 to 500, numberFormatRows(SheetSchemaConstants.SUBSCRIPTIONS_TAB_NAME)[nextDueColumn])
    }

    @Test
    fun longerSubscriptionsTabIsFormattedToItsLastRow() = runBlocking {
        server.addTab(SheetSchemaConstants.SUBSCRIPTIONS_TAB_NAME, rows = 800, columns = 15)

        val result = writeSubscription()

        assertEquals(emptyList<String>(), server.rejected)
        assertTrue("write failed: $result", result is Result.Success)
        assertEquals(800, server.tab(SheetSchemaConstants.SUBSCRIPTIONS_TAB_NAME)!!.rows)
        assertEquals(3 to 800, numberFormatRows(SheetSchemaConstants.SUBSCRIPTIONS_TAB_NAME)[nextDueColumn])
    }

    @Test
    fun newSubscriptionsTabIsSetUpFromTheFirstDataRow() = runBlocking {
        val result = writeSubscription()

        assertEquals(emptyList<String>(), server.rejected)
        assertTrue("write failed: $result", result is Result.Success)
        val formats = numberFormatRows(SheetSchemaConstants.SUBSCRIPTIONS_TAB_NAME)
        assertTrue("no number formats were applied", formats.isNotEmpty())
        formats.forEach { (column, rows) -> assertEquals("column $column", 3 to 500, rows) }
    }

    @Test
    fun newTripsTabIsSetUpFromTheFirstDataRow() = runBlocking {
        val result = server.client().ensureTripsTabExists(sheet, 2026)

        assertEquals(emptyList<String>(), server.rejected)
        assertTrue("setup failed: $result", result is Result.Success)
        val formats = numberFormatRows(SheetSchemaConstants.TRIPS_TAB_NAME)
        assertEquals(5, formats.size)
        formats.forEach { (column, rows) -> assertEquals("column $column", 3 to 200, rows) }
    }

    @Test
    fun theNextDueColumnExistsBeforeTheDashboardReadsIt() = runBlocking {
        server.addTab("Dashboard", rows = 1000, columns = 32)
        val subscriptions = server.addTab(SheetSchemaConstants.SUBSCRIPTIONS_TAB_NAME, rows = 500, columns = 15)
        val gateway = DashboardRemoteGatewayImpl(server.client(), okHttpClient = server.http())

        val result = gateway.regenerateDashboard(sheet, emptyList())

        assertEquals(emptyList<String>(), server.rejected)
        assertTrue("rewrite failed: $result", result is Result.Success)
        val sent = server.accepted.map { it.toString() }
        val widened = sent.indexOfFirst {
            it.contains("updateSheetProperties") && it.contains("\"sheetId\":${subscriptions.id},") &&
                it.contains("\"columnCount\":16")
        }
        val formula = sent.indexOfFirst { it.contains("Subscriptions'!P4") }
        assertTrue("the tab was never widened", widened >= 0)
        assertTrue("the Next due formula was never written", formula >= 0)
        assertTrue("formula written at $formula before the tab was widened at $widened", widened < formula)
    }

    @Test
    fun aFailedSubscriptionsSetupIsReportedAndLeavesNoHalfBuiltTab() = runBlocking {
        server.addTab("Sheet1", rows = 1000, columns = 26)
        server.refuseBatchContaining = "RECURRING EXPENSES"

        val result = server.client().provisionMasterWorkbook(sheet, listOf("Cash"), listOf("Food"), 2026)

        assertTrue("setup must report the failure: $result", result is Result.Error)
        assertEquals(null, server.tab(SheetSchemaConstants.SUBSCRIPTIONS_TAB_NAME))
    }

    @Test
    fun aFailedTripsSetupIsReportedAndLeavesNoHalfBuiltTab() = runBlocking {
        server.refuseBatchContaining = "Trip Name"

        val result = server.client().ensureTripsTabExists(sheet, 2026)

        assertTrue("setup must report the failure: $result", result is Result.Error)
        assertEquals(null, server.tab(SheetSchemaConstants.TRIPS_TAB_NAME))
    }

    @Test
    fun newWorkbookIsSetUpWithoutARefusedRequest() = runBlocking {
        server.addTab("Sheet1", rows = 1000, columns = 26)
        val client = server.client()

        val provisioned = client.provisionMasterWorkbook(sheet, listOf("Cash"), listOf("Food"), 2026)
        val subscriptions = writeSubscription()
        val trips = client.writeTripsTab(sheet, emptyList(), year = 2026)

        assertEquals(emptyList<String>(), server.rejected)
        assertTrue("provision failed: $provisioned", provisioned is Result.Success)
        assertTrue("subscriptions failed: $subscriptions", subscriptions is Result.Success)
        assertTrue("trips failed: $trips", trips is Result.Success)
    }
}
