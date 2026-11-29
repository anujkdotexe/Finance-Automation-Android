package com.financeautomation.data.remote

import com.financeautomation.core.model.Result
import com.financeautomation.domain.repository.PreferencesRepository
import com.financeautomation.testutil.SyncHarness
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

/** A workbook moved to the bin still accepts writes, so the routine Drive check has to notice it. */
class BinnedWorkbookTest {

    private fun drive(code: Int, body: String): GoogleDriveClient {
        val http = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(code).message("x")
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }).build()
        val tokens = object : TokenProvider {
            override fun getAccessToken(): String = "test_token"
            override fun refreshAccessToken(): String = "test_token"
        }
        return GoogleDriveClient(http, tokens)
    }

    private fun assertGone(result: Result<String?>) {
        val error = result as? Result.Error
        assertTrue("expected the workbook to be reported gone: $result", error?.exception is SheetNotFoundException)
    }

    @Test
    fun theDriveCheckReportsABinnedOrMissingFile() = runBlocking {
        assertGone(drive(200, """{"modifiedTime":"2026-11-28T10:00:00Z","trashed":true}""").getModifiedTime("file"))
        assertGone(drive(404, """{"error":{"code":404,"message":"File not found"}}""").getModifiedTime("file"))
        val usable = drive(200, """{"modifiedTime":"2026-11-28T10:00:00Z","trashed":false}""").getModifiedTime("file")
        assertEquals(Result.Success<String?>("2026-11-28T10:00:00Z"), usable)
    }

    @Test
    fun aBinnedWorkbookIsLookedForAgainWithoutWaitingForTomorrow() = runBlocking {
        val harness = SyncHarness()
        val year = Instant.ofEpochMilli(harness.now).atZone(ZoneId.of("Asia/Kolkata")).year
        val key = PreferencesRepository.keyLastWorkbookVerifiedDate(year)
        harness.preferences[key] = "checked today"
        harness.modifiedTimeFailure = SheetNotFoundException("test_sheet_id", "The workbook is in the bin")
        val requestsBefore = harness.syncRequests

        harness.repo.syncPendingTransactions(userInitiated = true)

        assertNull("the next resolve must check Drive again", harness.preferences[key])
        assertTrue("another sync must be asked for", harness.syncRequests > requestsBefore)
    }
}
