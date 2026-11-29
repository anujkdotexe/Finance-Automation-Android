package com.financeautomation.testutil

import com.financeautomation.data.remote.GoogleSheetsClient
import com.financeautomation.data.remote.TokenProvider
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.time.Clock

/**
 * A Google Sheets server that knows how big every tab is. Like Google, it answers a structural batch update with
 * HTTP 400, and applies none of it, when any request reaches past the rows or columns of a tab. It does not store
 * cell values, and it only checks the structural batch update, not writes made through the values endpoints.
 */
class GridLimitSheetsServer(private val clock: Clock = Clock.systemUTC()) {

    data class Tab(val id: Int, var title: String, var rows: Int, var columns: Int)

    private val tabs = mutableListOf<Tab>()
    private var nextId = 100

    /** A batch update whose text contains this is refused, to stand in for any other reason Google might have. */
    var refuseBatchContaining: String? = null

    /** The reason for every batch update that was refused. */
    val rejected = mutableListOf<String>()

    /** Every request of every batch update that was accepted, in order. */
    val accepted = mutableListOf<JsonObject>()

    fun addTab(title: String, rows: Int, columns: Int): Tab =
        Tab(nextId++, title, rows, columns).also { tabs.add(it) }

    fun tab(title: String): Tab? = tabs.firstOrNull { it.title == title }

    private val tokenProvider = object : TokenProvider {
        override fun getAccessToken(): String = "test_token"
        override fun refreshAccessToken(): String = "test_token"
    }

    fun http(): OkHttpClient =
        OkHttpClient.Builder().addInterceptor(Interceptor { chain -> respond(chain.request()) }).build()

    fun client(): GoogleSheetsClient = GoogleSheetsClient(
        http(),
        tokenProvider,
        clock = clock
    )

    private fun respond(request: Request): Response {
        val url = request.url.toString()
        var code = 200
        val body = when {
            request.method == "GET" && url.contains("values:batchGet") -> """{"valueRanges":[]}"""
            request.method == "GET" && url.contains("/values/") -> """{"values":[]}"""
            request.method == "GET" -> spreadsheetJson()
            request.method == "POST" && url.endsWith(":batchUpdate") && !url.contains("values") -> {
                val sent = request.body?.let { b -> okio.Buffer().also { b.writeTo(it) }.readUtf8() }.orEmpty()
                val refused = refuseBatchContaining?.takeIf { sent.contains(it) }
                val problem = if (refused != null) {
                    "Refused for the test"
                } else {
                    applyBatch(Json.parseToJsonElement(sent).jsonObject["requests"]!!.jsonArray)
                }
                if (problem == null) {
                    """{"replies":[]}"""
                } else {
                    code = 400
                    rejected.add(problem)
                    """{"error":{"code":400,"message":${JsonPrimitive(problem)},"status":"INVALID_ARGUMENT"}}"""
                }
            }
            else -> "{}"
        }
        return Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code == 200) "OK" else "Bad Request")
            .body(body.toResponseBody("application/json; charset=utf-8".toMediaType()))
            .build()
    }

    private fun spreadsheetJson(): String {
        val sheets = tabs.mapIndexed { index, t ->
            """{"properties":{"sheetId":${t.id},"title":${JsonPrimitive(t.title)},"index":$index,""" +
                """"gridProperties":{"rowCount":${t.rows},"columnCount":${t.columns}}}}"""
        }.joinToString(",")
        return """{"spreadsheetId":"test_sheet_id","sheets":[$sheets]}"""
    }

    /** Applies the requests in order and returns null, or changes nothing and returns why Google would refuse. */
    private fun applyBatch(requests: JsonArray): String? {
        val before = tabs.map { it.copy() }
        val idBefore = nextId
        requests.forEachIndexed { index, element ->
            val request = element.jsonObject
            val (kind, value) = request.entries.single()
            val problem = apply(kind, value.jsonObject)
            if (problem != null) {
                tabs.clear()
                tabs.addAll(before)
                nextId = idBefore
                return "Invalid requests[$index].$kind: $problem"
            }
        }
        requests.forEach { accepted.add(it.jsonObject) }
        return null
    }

    private fun apply(kind: String, body: JsonObject): String? {
        when (kind) {
            "addSheet" -> {
                val props = body["properties"]!!.jsonObject
                val grid = props["gridProperties"] as? JsonObject
                val title = props["title"]!!.jsonPrimitive.content
                if (tab(title) != null) return "A sheet with the name \"$title\" already exists"
                tabs.add(
                    Tab(
                        props.int("sheetId") ?: nextId++,
                        title,
                        grid?.int("rowCount") ?: 1000,
                        grid?.int("columnCount") ?: 26
                    )
                )
                return null
            }
            "deleteSheet" -> {
                val target = byId(body.int("sheetId") ?: 0) ?: return "No grid with that id"
                tabs.remove(target)
                return null
            }
            "updateSheetProperties" -> {
                val props = body["properties"]!!.jsonObject
                val target = byId(props.int("sheetId") ?: 0) ?: return "No grid with that id"
                (props["title"] as? JsonPrimitive)?.let { target.title = it.content }
                val grid = props["gridProperties"] as? JsonObject
                grid?.int("rowCount")?.let { target.rows = it }
                grid?.int("columnCount")?.let { target.columns = it }
                return null
            }
            "appendDimension" -> {
                val target = byId(body.int("sheetId") ?: 0) ?: return "No grid with that id"
                val length = body.int("length") ?: 0
                if (body.isRows()) target.rows += length else target.columns += length
                return null
            }
            "insertDimension", "deleteDimension" -> {
                val range = body["range"]!!.jsonObject
                val target = byId(range.int("sheetId") ?: 0) ?: return "No grid with that id"
                val length = (range.int("endIndex") ?: 0) - (range.int("startIndex") ?: 0)
                val change = if (kind == "insertDimension") length else -length
                if (range.isRows()) target.rows += change else target.columns += change
                return null
            }
            else -> {
                if (kind == "updateCells") checkWrittenCells(body)?.let { return it }
                return checkRanges(body)
            }
        }
    }

    /** Cells written from a start corner must fit in the tab. */
    private fun checkWrittenCells(body: JsonObject): String? {
        val start = body["start"] as? JsonObject ?: return null
        val rows = body["rows"] as? JsonArray ?: return null
        val target = byId(start.int("sheetId") ?: 0) ?: return "No grid with that id"
        val lastRow = (start.int("rowIndex") ?: 0) + rows.size
        val width = rows.maxOfOrNull { (it.jsonObject["values"] as? JsonArray)?.size ?: 0 } ?: 0
        val lastColumn = (start.int("columnIndex") ?: 0) + width
        return if (lastRow > target.rows || lastColumn > target.columns) {
            "Written cells exceed grid limits of ${target.title}. Max rows: ${target.rows}, max columns: ${target.columns}"
        } else {
            null
        }
    }

    /** Walks a request and checks every grid range, dimension range and cell position inside it. */
    private fun checkRanges(element: JsonElement): String? {
        if (element is JsonArray) return element.firstNotNullOfOrNull { checkRanges(it) }
        if (element !is JsonObject) return null
        val isGridRange = listOf("startRowIndex", "endRowIndex", "startColumnIndex", "endColumnIndex")
            .any { it in element }
        val isDimensionRange = "dimension" in element && ("startIndex" in element || "endIndex" in element)
        val isPosition = "rowIndex" in element || "columnIndex" in element
        if (isGridRange || isDimensionRange || isPosition) {
            val target = byId(element.int("sheetId") ?: 0) ?: return "No grid with that id"
            val fits = when {
                isGridRange -> fits(element.int("startRowIndex"), element.int("endRowIndex"), target.rows) &&
                    fits(element.int("startColumnIndex"), element.int("endColumnIndex"), target.columns)
                isDimensionRange -> fits(
                    element.int("startIndex"),
                    element.int("endIndex"),
                    if (element.isRows()) target.rows else target.columns
                )
                else -> (element.int("rowIndex") ?: 0) < target.rows &&
                    (element.int("columnIndex") ?: 0) < target.columns
            }
            if (!fits) {
                return "Range $element exceeds grid limits of ${target.title}. " +
                    "Max rows: ${target.rows}, max columns: ${target.columns}"
            }
        }
        return element.values.firstNotNullOfOrNull { checkRanges(it) }
    }

    private fun fits(start: Int?, end: Int?, size: Int): Boolean =
        (start == null || start < size) && (end == null || end <= size)

    private fun byId(id: Int): Tab? = tabs.firstOrNull { it.id == id }

    private fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.content?.toIntOrNull()

    private fun JsonObject.isRows(): Boolean = (this["dimension"] as? JsonPrimitive)?.content == "ROWS"
}
