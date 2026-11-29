package com.financeautomation.domain.usecase

import com.financeautomation.testutil.SyncHarness
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

/** The monthly carry runs at once when a ledger is first connected, and only then. */
class CarryWhenLedgerConnectedTest {

    private val harness = SyncHarness()
    private var asked = 0

    private fun start() = CarryWhenLedgerConnected(harness.prefs) { asked++ }

    @Test
    fun nothingIsAskedUntilBothTheAccountAndTheWorkbookAreThere() = runBlocking {
        start().watch(flowOf(null), flowOf(null))
        start().watch(flowOf("me@example.com"), flowOf(null))
        start().watch(flowOf(null), flowOf("sheet_one"))

        assertEquals(0, asked)
    }

    @Test
    fun itAsksOnceWhenTheyConnectDuringSetUp() = runBlocking {
        start().watch(flowOf("me@example.com"), flow { emit(null); emit("sheet_one"); emit("sheet_one") })

        assertEquals(1, asked)
    }

    @Test
    fun signingOutAndInAgainAsksAgain() = runBlocking {
        start().watch(flow { emit("me@example.com"); emit(null); emit("me@example.com") }, flowOf("sheet_one"))

        assertEquals(2, asked)
    }

    @Test
    fun aLaterStartAsksNothingButANewWorkbookAsksAgain() = runBlocking {
        start().watch(flowOf("me@example.com"), flowOf("sheet_one"))
        start().watch(flowOf("me@example.com"), flowOf("sheet_one"))
        assertEquals(1, asked)

        start().watch(flowOf("me@example.com"), flowOf("sheet_two"))
        assertEquals(2, asked)
    }
}
