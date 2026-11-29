package com.financeautomation.presentation.components

/** The kinds of money received that the app tells apart on screen. */
internal enum class InflowKind { INCOME, REFUND, SETTLEMENT, TRANSFER }

/**
 * The kind behind a saved inflow type. The sheet and the forms save words such as "Friend Settlement",
 * "Self Transfer", "Refund / Return" and "Income / Salary"; older entries may hold codes such as SELF_TRANSFER.
 */
internal fun inflowKind(inflowType: String): InflowKind {
    val text = inflowType.trim().lowercase()
    return when {
        "settlement" in text -> InflowKind.SETTLEMENT
        "transfer" in text -> InflowKind.TRANSFER
        "refund" in text || "return" in text -> InflowKind.REFUND
        else -> InflowKind.INCOME
    }
}
