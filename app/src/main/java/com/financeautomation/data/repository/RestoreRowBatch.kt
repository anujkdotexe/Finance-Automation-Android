package com.financeautomation.data.repository

import com.financeautomation.core.constants.SheetSchemaConstants
import com.financeautomation.core.model.Result
import com.financeautomation.data.remote.GoogleSheetsClient
import com.financeautomation.domain.model.TableType

/** One row to copy into a new or replaced workbook exactly as this device holds it. */
internal data class RestoreRow(
    val queueId: Long,
    val tab: String,
    val table: TableType,
    val uuid: String,
    val cells: List<Any?>
)

/**
 * Copies many rows into one workbook with a single read of the tables and a single write, so a refill does not run
 * into Google's per minute limits. A row whose id is already in its table is not written again, which makes a
 * repeat after a lost reply safe: the one write either landed whole or not at all.
 */
internal class RestoreRowBatch(private val sheets: GoogleSheetsClient) {

    private data class Columns(val first: String, val last: String, val key: String, val id: String)

    private fun columns(table: TableType): Columns = when (table) {
        TableType.DEBIT -> Columns("A", "L", "A", SheetSchemaConstants.COL_LETTER_DEBIT_UUID)
        TableType.INFLOW -> Columns("N", "U", "N", SheetSchemaConstants.COL_LETTER_INFLOW_UUID)
        TableType.PAYABLE -> Columns("W", "AC", "W", SheetSchemaConstants.COL_LETTER_PAYABLE_UUID)
    }

    /** The sheet row each of [rows] is in afterwards, by queue id. */
    suspend fun write(spreadsheetId: String, rows: List<RestoreRow>): Result<Map<Long, Int>> {
        val tabs = rows.map { it.tab }.distinct()
        for (tab in tabs) {
            val ready = sheets.ensureMonthTabReady(spreadsheetId, tab)
            if (ready is Result.Error) return Result.Error(ready.exception)
        }
        val tables = rows.map { it.tab to it.table }.distinct()
        val ranges = tables.flatMap { (tab, table) ->
            val c = columns(table)
            listOf("'$tab'!${c.key}$FIRST_ROW:${c.key}", "'$tab'!${c.id}$FIRST_ROW:${c.id}")
        }
        val read = sheets.batchGetValuesOrdered(spreadsheetId, ranges)
        if (read is Result.Error) return Result.Error(read.exception)
        val values = (read as Result.Success).data.map { range -> range.second.map { it.firstOrNull()?.toString().orEmpty().trim() } }
        if (values.size != ranges.size) return Result.Error(IllegalStateException("The sheet did not answer for every column"))

        val placed = mutableMapOf<Long, Int>()
        val updates = linkedMapOf<String, List<List<Any?>>>()
        val lastRowByTab = mutableMapOf<String, Int>()
        val addedByTab = mutableMapOf<String, Int>()
        tables.forEachIndexed { index, (tab, table) ->
            val keys = values[index * 2]
            val ids = values[index * 2 + 1]
            val mine = rows.filter { it.tab == tab && it.table == table }
            val missing = mutableListOf<RestoreRow>()
            for (row in mine) {
                val at = ids.indexOfFirst { it.equals(row.uuid, ignoreCase = true) }
                if (at >= 0) placed[row.queueId] = FIRST_ROW + at else missing.add(row)
            }
            if (missing.isEmpty()) return@forEachIndexed
            val lastUsed = maxOf(keys.indexOfLast { it.isNotEmpty() }, ids.indexOfLast { it.isNotEmpty() })
            val start = FIRST_ROW + lastUsed + 1
            val end = start + missing.size - 1
            val c = columns(table)
            updates["'$tab'!${c.first}$start:${c.last}$end"] = missing.map { it.cells }
            updates["'$tab'!${c.id}$start:${c.id}$end"] = missing.map { listOf<Any?>(it.uuid) }
            missing.forEachIndexed { offset, row -> placed[row.queueId] = start + offset }
            lastRowByTab[tab] = maxOf(lastRowByTab[tab] ?: 0, end)
            addedByTab[tab] = (addedByTab[tab] ?: 0) + missing.size
        }

        for ((tab, lastRow) in lastRowByTab) {
            val room = sheets.ensureGridCapacityBeforeAppend(
                spreadsheetId, tab, threshold = ROOM_ROWS, expandBy = addedByTab.getValue(tab) + EXTRA_ROWS,
                requiredRow = lastRow
            )
            if (room is Result.Error) return Result.Error(room.exception)
        }
        if (updates.isNotEmpty()) {
            val written = sheets.batchUpdateValues(spreadsheetId, updates)
            if (written is Result.Error) return Result.Error(written.exception)
        }
        return Result.Success(placed)
    }

    private companion object {
        const val FIRST_ROW = 4
        const val ROOM_ROWS = 20
        const val EXTRA_ROWS = 100
    }
}
