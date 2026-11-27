package com.financeautomation.data.repository

import com.financeautomation.core.constants.ConfigConstants
import com.financeautomation.core.model.Result
import com.financeautomation.core.utils.Diagnostics
import com.financeautomation.core.utils.safeCall
import com.financeautomation.data.remote.GoogleSheetsClient
import com.financeautomation.domain.model.ConfigRow
import com.financeautomation.domain.repository.ConfigRepository
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.format.DateTimeParseException

/**
 * Implementation of [ConfigRepository] reading and writing to the hidden Google Sheets Config tab.
 * Schema v1:
 * Row 1: Type | Key | Value1 | Value2 | Value3 | Value4 | UpdatedAt | UpdatedBy | Deleted
 * Row 2: meta | schemaVersion | 1
 * Row 3+: Items (account, category, person, trip, pref)
 */
class ConfigRepositoryImpl(
    private val googleSheetsClient: GoogleSheetsClient,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clock: Clock = Clock.systemUTC()
) : ConfigRepository {

    /**
     * Parses an UpdatedAt cell. A value later than now plus [MAX_FUTURE_SKEW] (typed by hand or written by a phone with
     * a wrong clock) is cut to that limit, so one such row cannot block every later edit of its item. Returns the
     * parsed instant and whether it was cut.
     */
    private fun parseUpdatedAt(text: String): Pair<Instant, Boolean> {
        val parsed = try {
            if (text.isNotBlank()) Instant.parse(text.trim()) else Instant.EPOCH
        } catch (e: DateTimeParseException) {
            Diagnostics.record("ConfigRepositoryImpl", "parseUpdatedAt: ${e.javaClass.simpleName}")
            Instant.EPOCH
        }
        val limit = clock.instant().plus(MAX_FUTURE_SKEW)
        return if (parsed.isAfter(limit)) limit to true else parsed to false
    }

    override suspend fun readAll(spreadsheetId: String): Result<List<ConfigRow>> = withContext(ioDispatcher) {
        safeCall {
            ensureConfigTabInitialized(spreadsheetId)

            val rangeResult = googleSheetsClient.getRangeValuesRaw(spreadsheetId, "'${ConfigConstants.CONFIG_TAB_NAME}'!A1:I${ConfigConstants.MAX_CONFIG_ROWS}")
            if (rangeResult is Result.Error) {
                throw rangeResult.exception
            }

            val rows = (rangeResult as Result.Success).data
            if (rows.isEmpty() || rows.size < 2) {
                return@safeCall emptyList<ConfigRow>()
            }

            val configRows = mutableListOf<ConfigRow>()
            var clampedCount = 0
            var tooLongCount = 0
            var badCharsCount = 0
            if (rows.size >= ConfigConstants.MAX_CONFIG_ROWS) {
                Diagnostics.record("ConfigRepositoryImpl", "CONFIG_ROW_LIMIT: ${ConfigConstants.MAX_CONFIG_ROWS}")
            }

            // Row index is 1-based; row 1 is header, row 2 is meta, data rows start at row 3 (index 2)
            for (i in 1 until rows.size) {
                val rowCells = rows[i]
                if (rowCells.isEmpty()) continue

                val type = rowCells.getOrNull(0)?.toString()?.trim().orEmpty()
                val key = rowCells.getOrNull(1)?.toString()?.trim().orEmpty()
                if (type.isBlank() || key.isBlank()) continue

                val v1 = rowCells.getOrNull(2)?.toString().orEmpty()
                val v2 = rowCells.getOrNull(3)?.toString().orEmpty()
                val v3 = rowCells.getOrNull(4)?.toString().orEmpty()
                val v4 = rowCells.getOrNull(5)?.toString().orEmpty()
                val updatedStr = rowCells.getOrNull(6)?.toString().orEmpty()
                val updatedBy = rowCells.getOrNull(7)?.toString().orEmpty()
                val deletedStr = rowCells.getOrNull(8)?.toString()?.trim().orEmpty()

                // A cell that is too long or holds control or direction-changing characters is not a name or value the
                // app wrote. The whole row is skipped and counted, never partly used.
                val valueLimit = if (type.equals(ConfigConstants.TYPE_SUBSCRIPTION, ignoreCase = true)) {
                    ConfigConstants.MAX_SUBSCRIPTION_VALUE_LENGTH
                } else {
                    ConfigConstants.MAX_VALUE_LENGTH
                }
                if (type.length > ConfigConstants.MAX_KEY_LENGTH || key.length > ConfigConstants.MAX_KEY_LENGTH ||
                    listOf(v1, v2, v3, v4, updatedBy).any { it.length > valueLimit }
                ) {
                    tooLongCount++
                    continue
                }
                if (listOf(type, key, v1, v2, v3, v4, updatedBy).any { hasUnsafeCharacters(it) }) {
                    badCharsCount++
                    continue
                }

                val (updatedAt, clamped) = parseUpdatedAt(updatedStr)
                if (clamped) clampedCount++

                val isDeleted = deletedStr.equals("true", ignoreCase = true)

                configRows.add(
                    ConfigRow(
                        type = type,
                        key = key,
                        values = listOf(v1, v2, v3, v4),
                        updatedAt = updatedAt,
                        updatedBy = updatedBy,
                        deleted = isDeleted
                    )
                )
            }

            if (clampedCount > 0) {
                Diagnostics.record("ConfigRepositoryImpl", "UPDATED_AT_CLAMPED: $clampedCount")
            }
            if (tooLongCount > 0) Diagnostics.record("ConfigRepositoryImpl", "CONFIG_ROW_TOO_LONG: $tooLongCount")
            if (badCharsCount > 0) Diagnostics.record("ConfigRepositoryImpl", "CONFIG_ROW_BAD_CHARS: $badCharsCount")
            keepNewestPerKey(configRows)
        }
    }

    /** True for control characters, line and paragraph separators, and format characters such as direction marks. */
    private fun hasUnsafeCharacters(text: String): Boolean = text.any {
        when (Character.getType(it).toByte()) {
            Character.CONTROL, Character.FORMAT, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR -> true
            else -> false
        }
    }

    /**
     * Two rows with the same key (two devices appended at once, or a hand edit) must not both reach the local
     * database, because which one wins would depend on the order of the rows. The row with the newest UpdatedAt is
     * kept; on equal stamps the tombstone is kept.
     */
    private fun keepNewestPerKey(rows: List<ConfigRow>): List<ConfigRow> {
        val byKey = LinkedHashMap<String, ConfigRow>()
        var dropped = 0
        for (row in rows) {
            val current = byKey[row.compositeKey]
            if (current == null) {
                byKey[row.compositeKey] = row
                continue
            }
            dropped++
            val newer = row.updatedAt > current.updatedAt ||
                (row.updatedAt == current.updatedAt && row.deleted && !current.deleted)
            if (newer) byKey[row.compositeKey] = row
        }
        if (dropped > 0) Diagnostics.record("ConfigRepositoryImpl", "CONFIG_DUPLICATE_KEYS: $dropped")
        return byKey.values.toList()
    }

    override suspend fun upsert(spreadsheetId: String, rows: List<ConfigRow>): Result<Set<String>> = withContext(ioDispatcher) {
        safeCall {
            if (rows.isEmpty()) return@safeCall emptySet<String>()

            ensureConfigTabInitialized(spreadsheetId)

            // Read existing rows to map composite keys to row indices and remote edit timestamps
            val rangeResult = googleSheetsClient.getRangeValuesRaw(spreadsheetId, "'${ConfigConstants.CONFIG_TAB_NAME}'!A1:G${ConfigConstants.MAX_CONFIG_ROWS}")
            if (rangeResult is Result.Error) throw rangeResult.exception
            val existingCells = (rangeResult as Result.Success).data

            data class ExistingRowMeta(val rowIndex: Int, val updatedAt: Instant, val futureStamped: Boolean)
            val keyToMetaMap = mutableMapOf<String, ExistingRowMeta>()
            var duplicateRows = 0
            for (i in existingCells.indices) {
                val row = existingCells[i]
                val type = row.getOrNull(0)?.toString()?.trim().orEmpty()
                val key = row.getOrNull(1)?.toString()?.trim().orEmpty()
                if (type.isNotBlank() && key.isNotBlank()) {
                    val (updatedAt, futureStamped) = parseUpdatedAt(row.getOrNull(6)?.toString().orEmpty())
                    val compositeKey = ConfigRow.compositeKeyOf(type, key)
                    val first = keyToMetaMap[compositeKey]
                    if (first == null) {
                        keyToMetaMap[compositeKey] = ExistingRowMeta(i + 1, updatedAt, futureStamped)
                    } else {
                        // A later duplicate is left alone. Writes go to the first row; the conflict check uses the
                        // newest stamp of the duplicates so a local edit cannot lose to a row it does not replace.
                        duplicateRows++
                        keyToMetaMap[compositeKey] = first.copy(
                            updatedAt = maxOf(first.updatedAt, updatedAt),
                            futureStamped = first.futureStamped || futureStamped
                        )
                    }
                }
            }
            if (duplicateRows > 0) Diagnostics.record("ConfigRepositoryImpl", "CONFIG_DUPLICATE_KEYS: $duplicateRows")

            val updatesMap = mutableMapOf<String, List<List<Any?>>>()
            val newRowsToAppend = mutableListOf<List<Any?>>()
            val writtenKeys = mutableSetOf<String>()

            for (row in rows) {
                val compositeKey = row.compositeKey
                val existingMeta = keyToMetaMap[compositeKey]
                if (existingMeta != null) {
                    // Conflict resolution: only overwrite if local row is as new or newer than remote row. A remote
                    // stamp beyond the allowed future skew is not a real edit time: the local row replaces it, which
                    // also repairs the cell. Without this a local edit (stamped now) could never beat it.
                    if (existingMeta.futureStamped || row.updatedAt >= existingMeta.updatedAt) {
                        updatesMap["'${ConfigConstants.CONFIG_TAB_NAME}'!A${existingMeta.rowIndex}:I${existingMeta.rowIndex}"] = listOf(row.toRowCells())
                        writtenKeys.add(compositeKey)
                    }
                } else {
                    // New row to append
                    newRowsToAppend.add(row.toRowCells())
                    writtenKeys.add(compositeKey)
                }
            }

            if (newRowsToAppend.isNotEmpty()) {
                val startRow = existingCells.size + 1
                val endRow = startRow + newRowsToAppend.size - 1
                updatesMap["'${ConfigConstants.CONFIG_TAB_NAME}'!A$startRow:I$endRow"] = newRowsToAppend
            }

            if (updatesMap.isNotEmpty()) {
                val updateRes = googleSheetsClient.batchUpdateValues(spreadsheetId, updatesMap, valueInputOption = "RAW")
                if (updateRes is Result.Error) throw updateRes.exception
            }

            val localRowsToClear = mutableListOf<String>()
            for (i in existingCells.indices) {
                if (i < 2) continue
                val row = existingCells[i]
                val type = row.getOrNull(0)?.toString()?.trim().orEmpty()
                val key = row.getOrNull(1)?.toString()?.trim().orEmpty()
                if (type.equals(ConfigConstants.TYPE_PREF, ignoreCase = true) || type.equals("preference", ignoreCase = true)) {
                    if (ConfigConstants.isLocalOnlyPref(key)) {
                        val rowIndex = i + 1
                        localRowsToClear.add("'${ConfigConstants.CONFIG_TAB_NAME}'!A$rowIndex:I$rowIndex")
                    }
                }
            }
            if (localRowsToClear.isNotEmpty()) {
                Diagnostics.record("ConfigRepositoryImpl", "CONFIG_CLEARED_LOCAL_ROWS: ${localRowsToClear.size}")
                googleSheetsClient.batchClearValues(spreadsheetId, localRowsToClear)
            }

            writtenKeys
        }
    }

    override suspend fun clearLocalOnlyRows(spreadsheetId: String): Result<Int> = withContext(ioDispatcher) {
        safeCall {
            ensureConfigTabInitialized(spreadsheetId)
            val rangeResult = googleSheetsClient.getRangeValuesRaw(
                spreadsheetId,
                "'${ConfigConstants.CONFIG_TAB_NAME}'!A1:B${ConfigConstants.MAX_CONFIG_ROWS}"
            )
            if (rangeResult is Result.Error) throw rangeResult.exception
            val existingCells = (rangeResult as Result.Success).data
            val rowsToClear = mutableListOf<String>()
            for (i in existingCells.indices) {
                if (i < 2) continue // skip header and meta row
                val row = existingCells[i]
                val type = row.getOrNull(0)?.toString()?.trim().orEmpty()
                val key = row.getOrNull(1)?.toString()?.trim().orEmpty()
                if (type.equals(ConfigConstants.TYPE_PREF, ignoreCase = true) || type.equals("preference", ignoreCase = true)) {
                    if (ConfigConstants.isLocalOnlyPref(key)) {
                        val rowIndex = i + 1
                        rowsToClear.add("'${ConfigConstants.CONFIG_TAB_NAME}'!A$rowIndex:I$rowIndex")
                    }
                }
            }
            if (rowsToClear.isNotEmpty()) {
                Diagnostics.record("ConfigRepositoryImpl", "CONFIG_CLEARED_LOCAL_ROWS: ${rowsToClear.size}")
                val clearRes = googleSheetsClient.batchClearValues(spreadsheetId, rowsToClear)
                if (clearRes is Result.Error) throw clearRes.exception
            }
            rowsToClear.size
        }
    }

    override suspend fun tombstone(
        spreadsheetId: String,
        type: String,
        key: String,
        deviceId: String
    ): Result<Unit> = withContext(ioDispatcher) {
        safeCall {
            val tombstoneRow = ConfigRow(
                type = type,
                key = key,
                values = listOf("", "", "", ""),
                updatedAt = clock.instant(),
                updatedBy = deviceId,
                deleted = true
            )
            val res = upsert(spreadsheetId, listOf(tombstoneRow))
            if (res is Result.Error) throw res.exception
        }
    }

    private suspend fun ensureConfigTabInitialized(spreadsheetId: String) {
        val tabsResult = googleSheetsClient.getSheetTabsWithIds(spreadsheetId)
        val tabs = if (tabsResult is Result.Success) tabsResult.data else emptyMap()

        if (!tabs.containsKey(ConfigConstants.CONFIG_TAB_NAME)) {
            // Create tab Config and hide it
            val addSheetRequest = listOf(
                mapOf(
                    "addSheet" to mapOf(
                        "properties" to mapOf(
                            "title" to ConfigConstants.CONFIG_TAB_NAME,
                            "hidden" to true
                        )
                    )
                )
            )
            googleSheetsClient.batchUpdate(spreadsheetId, addSheetRequest)

            // Write Row 1 header and Row 2 metadata
            val initialRows = listOf(
                listOf("Type", "Key", "Value1", "Value2", "Value3", "Value4", "UpdatedAt", "UpdatedBy", "Deleted"),
                listOf(ConfigConstants.TYPE_META, ConfigConstants.KEY_SCHEMA_VERSION, ConfigConstants.CONFIG_SCHEMA_VERSION, "", "", "", clock.instant().toString(), "system", "")
            )
            val initUpdate = mapOf(
                "'${ConfigConstants.CONFIG_TAB_NAME}'!A1:I2" to initialRows
            )
            googleSheetsClient.batchUpdateValues(spreadsheetId, initUpdate, valueInputOption = "RAW")
        }
    }

    companion object {
        /** A Config UpdatedAt later than now by more than this is treated as now plus this. */
        val MAX_FUTURE_SKEW: Duration = Duration.ofMinutes(5)
    }
}
