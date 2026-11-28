package com.financeautomation.data.remote

import com.financeautomation.core.model.Result
import com.financeautomation.money.FakeSheetApplier
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Repair gives the rows of existing month tabs their formats and never touches what they hold. Invented data. */
class MonthTabRowFormatRepairTest {

    private val sheet = FakeSheetApplier(mutableListOf("Oct26", "Nov26", "Dec26", "Config"))

    init {
        // November is a tab of the older layout: no Note column, so the inflow table starts at M
        sheet.setCell("Nov26", 3, 12, "")
        sheet.setCell("Nov26", 3, 13, "Date")
        // December has a header row of neither layout
        sheet.setCell("Dec26", 3, 12, "My own column")
        sheet.setCell("Oct26", 4, 28, 46300.0)
        sheet.setCell("Nov26", 4, 4, "Lunch")
    }

    private data class Format(val sheetId: Int, val column: Int, val type: String)

    private fun writes() = sheet.calls.filter { it.method == "POST" }

    private fun formatsIn(body: String): List<Format> =
        Json.parseToJsonElement(body).jsonObject["requests"]!!.jsonArray.map { element ->
            val request: JsonObject = element.jsonObject
            assertEquals("only formatting requests are sent", setOf("repeatCell"), request.keys)
            val repeat = request["repeatCell"]!!.jsonObject
            val cell = repeat["cell"]!!.jsonObject
            assertEquals("no value is written", setOf("userEnteredFormat"), cell.keys)
            assertTrue(repeat["fields"]!!.jsonPrimitive.content.startsWith("userEnteredFormat"))
            val range = repeat["range"]!!.jsonObject
            assertEquals("the header rows are left alone", 3, range["startRowIndex"]!!.jsonPrimitive.int)
            Format(
                range["sheetId"]!!.jsonPrimitive.int,
                range["startColumnIndex"]!!.jsonPrimitive.int,
                cell["userEnteredFormat"]!!.jsonObject["numberFormat"]!!.jsonObject["type"]!!.jsonPrimitive.content
            )
        }

    private fun contents(): String =
        listOf("Oct26", "Nov26", "Dec26").joinToString { tab -> (3..5).joinToString { sheet.getRow(tab, it).toString() } }

    @Test
    fun everyKnownMonthTabGetsItsLayoutsFormatsAndNoValues() = runBlocking {
        val before = contents()

        val result = sheet.client().applyMonthTabRowFormats("test_sheet_id")

        assertEquals(2, (result as Result.Success).data)
        assertEquals(before, contents())
        val formats = formatsIn(writes().single().body)
        assertEquals("the tab of neither layout is left alone", setOf(0, 1), formats.map { it.sheetId }.toSet())
        fun columns(sheetId: Int, type: String) =
            formats.filter { it.sheetId == sheetId && it.type == type }.map { it.column }.toSet()
        assertEquals(setOf(0, 13, 22, 27), columns(0, "DATE"))
        assertEquals(setOf(2, 3, 4, 5, 7, 10, 11), columns(0, "TEXT"))
        assertEquals(setOf(6, 8, 9, 19, 26), columns(0, "CURRENCY"))
        assertEquals(setOf(1, 14, 23), columns(0, "TIME"))
        assertEquals(setOf(0, 12, 21, 26), columns(1, "DATE"))
        assertEquals(setOf(2, 3, 4, 5, 7, 10), columns(1, "TEXT"))
        assertEquals(setOf(6, 8, 9, 18, 25), columns(1, "CURRENCY"))
        assertEquals(setOf(1, 13, 22), columns(1, "TIME"))
    }

    @Test
    fun aHeaderThatCannotBeReadFailsAndFormatsNothing() = runBlocking {
        sheet.failSingleRangeReads = true

        val result = sheet.client().applyMonthTabRowFormats("test_sheet_id")

        assertTrue(result is Result.Error)
        assertTrue(writes().isEmpty())
    }
}
