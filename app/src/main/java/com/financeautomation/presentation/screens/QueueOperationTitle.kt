package com.financeautomation.presentation.screens

import androidx.annotation.StringRes
import com.financeautomation.R
import com.financeautomation.data.local.entity.SyncQueueEntity

/** The plain name shown for a waiting sheet update. A code name is never shown on screen. */
@StringRes
internal fun queueOperationTitle(operationType: String): Int = when (operationType) {
    SyncQueueEntity.OP_CONFIG_PUSH -> R.string.queue_op_settings_update
    SyncQueueEntity.OP_RESTORE_INFLOW -> R.string.queue_op_income_restore
    SyncQueueEntity.OP_RESTORE_PAYABLE -> R.string.queue_op_payable_restore
    SyncQueueEntity.OP_LOG_CREDIT -> R.string.queue_op_friend_settlement
    SyncQueueEntity.OP_LOG_PAYABLE -> R.string.queue_op_friend_payable
    SyncQueueEntity.OP_LOG_REPAYMENT -> R.string.queue_op_repayment
    SyncQueueEntity.OP_CARRY_FORWARD -> R.string.queue_op_monthly_rollover
    SyncQueueEntity.OP_YEAR_CLOSE -> R.string.queue_op_year_end_close
    SyncQueueEntity.OP_INSERT -> R.string.queue_op_expense_insert
    SyncQueueEntity.OP_UPDATE -> R.string.queue_op_expense_update
    SyncQueueEntity.OP_VOID -> R.string.queue_op_expense_void
    SyncQueueEntity.OP_VOID_INFLOW -> R.string.queue_op_income_void
    else -> R.string.queue_op_other
}
