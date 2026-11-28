package com.financeautomation.presentation.screens

import com.financeautomation.R
import com.financeautomation.data.local.entity.SyncQueueEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class QueueOperationTitleTest {

    /** Every operation type declared on the queue, so a new one cannot be added without a name. */
    private val operations: List<String> = SyncQueueEntity::class.java.declaredFields
        .plus(SyncQueueEntity.Companion::class.java.declaredFields)
        .filter { it.name.startsWith("OP_") }
        .map { field ->
            field.isAccessible = true
            field.get(null) as String
        }
        .distinct()

    @Test
    fun everyQueuedOperationHasItsOwnName() {
        assertTrue("operation types were not found: $operations", operations.size >= 12)
        operations.forEach { operation ->
            assertNotEquals("$operation has no name", R.string.queue_op_other, queueOperationTitle(operation))
        }
        assertEquals(operations.size, operations.map { queueOperationTitle(it) }.distinct().size)
    }

    @Test
    fun anUnknownOperationGetsAPlainName() {
        assertEquals(R.string.queue_op_other, queueOperationTitle("SOMETHING_NEW"))
    }
}
