package com.financeautomation.data.remote

import com.financeautomation.core.model.Result
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertTrue
import org.junit.Test

/** Two syncs can both find the Config tab missing; the second one to add it is refused by Google. */
class ConfigTabRaceTest {

    private fun manager(appearsAfterRefusal: Boolean): ConfigSheetManager {
        var refused = false
        val http = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
            val request = chain.request()
            var code = 200
            val body = if (request.method == "POST") {
                refused = true
                code = 400
                """{"error":{"code":400,"message":"A sheet with the name Config already exists","status":"INVALID_ARGUMENT"}}"""
            } else {
                val extra = if (refused && appearsAfterRefusal) {
                    """,{"properties":{"sheetId":2,"title":"Config"}}"""
                } else {
                    ""
                }
                """{"sheets":[{"properties":{"sheetId":1,"title":"Dashboard"}}$extra]}"""
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("x")
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }).build()
        val tokens = object : TokenProvider {
            override fun getAccessToken(): String = "test_token"
            override fun refreshAccessToken(): String = "test_token"
        }
        return ConfigSheetManager(GoogleSheetsClient(http, tokens), http, tokens)
    }

    @Test
    fun aTabAddedByAnotherSyncCountsAsReady() = runBlocking {
        val result = manager(appearsAfterRefusal = true).ensureConfigTabExists("test_sheet_id")

        assertTrue("expected success: $result", result is Result.Success)
    }

    @Test
    fun aRefusalWithoutTheTabIsStillAnError() = runBlocking {
        val result = manager(appearsAfterRefusal = false).ensureConfigTabExists("test_sheet_id")

        assertTrue("expected an error: $result", result is Result.Error)
    }
}
