package com.financeautomation.data.account

import com.financeautomation.data.local.entity.SyncQueueEntity
import org.junit.Assert.assertEquals
import org.junit.Test

/** The account switch warning counts what the user would lose, not the steps the app queued for itself. */
class UnsentUserEntriesTest {

    private fun item(operation: String) = SyncQueueEntity(transactionId = operation, operationType = operation, payloadJson = "{}")

    @Test
    fun stepsTheAppQueuedForItselfAreNotUserEntries() {
        val queue = listOf(
            item(SyncQueueEntity.OP_CARRY_FORWARD), item(SyncQueueEntity.OP_YEAR_CLOSE),
            item(SyncQueueEntity.OP_CONFIG_PUSH), item(SyncQueueEntity.OP_INSERT), item(SyncQueueEntity.OP_VOID)
        )

        assertEquals(
            listOf(SyncQueueEntity.OP_INSERT, SyncQueueEntity.OP_VOID),
            RoomAccountDataStore.userEntries(queue).map { it.operationType }
        )
    }
}
