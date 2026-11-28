package com.financeautomation.presentation.flows

import com.financeautomation.data.local.entity.PendingCaptureEntity
import java.util.Locale

/** What a captured money received alert already knows, so the income form does not ask for it again. */
data class IncomePrefill(
    val captureId: String,
    val amountText: String,
    val account: String?,
    val sender: String,
    val note: String,
    val timestamp: Long
) {
    companion object {
        /** Null for anything that is not money received. */
        fun from(capture: PendingCaptureEntity?): IncomePrefill? {
            if (capture == null || !capture.kind.equals(PendingCaptureEntity.KIND_CREDIT, ignoreCase = true)) return null
            val amount = capture.amount?.takeIf { it > 0.0 }
            val amountText = when {
                amount == null -> ""
                amount % 1.0 == 0.0 -> String.format(Locale.US, "%.0f", amount)
                else -> String.format(Locale.US, "%.2f", amount)
            }
            return IncomePrefill(
                captureId = capture.id,
                amountText = amountText,
                account = capture.inferredAccount?.takeIf { it.isNotBlank() },
                sender = capture.payee.trim(),
                note = capture.note.trim(),
                timestamp = capture.timestamp
            )
        }
    }
}
