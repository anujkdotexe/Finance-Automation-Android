package com.financeautomation.data.remote

import com.financeautomation.core.model.Result
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * A ledger someone else shared with the signed in account must never be taken for the account's own. This server
 * holds only such shared files and, as Drive does, leaves them out when the search asks for the user's own files.
 */
class DriveOwnFilesOnlyTest {

    private val json = "application/json; charset=utf-8".toMediaType()
    private val tokens = object : TokenProvider {
        override fun getAccessToken(): String = "test_token"
        override fun refreshAccessToken(): String = "test_token"
    }

    private fun client(): GoogleDriveClient {
        val http = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
            val request = chain.request()
            val body = if (request.method == "GET") {
                val query = request.url.queryParameter("q").orEmpty()
                if ("'me' in owners" in query) """{"files":[]}""" else """{"files":[{"id":"shared_by_someone_else"}]}"""
            } else {
                """{"id":"created_new"}"""
            }
            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(body.toResponseBody(json))
                .build()
        }).build()
        return GoogleDriveClient(http, tokens)
    }

    private fun <T> value(result: Result<T>): T = (result as Result.Success).data

    @Test
    fun aSharedWorkbookIsNotFoundForTheYearOrByName() = runBlocking {
        assertEquals(null, value(client().findWorkbookForYear(2026)))
        assertEquals(null, value(client().searchSpreadsheet("Finance2026")))
    }

    @Test
    fun aSharedFolderOrWorkbookIsNotReusedAndANewOneIsMade() = runBlocking {
        assertEquals("created_new", value(client().findOrCreateFolder("Personal Finance")))
        assertEquals("created_new", value(client().findOrCreateSpreadsheet("folder", "Finance2026", 2026)))
    }
}
