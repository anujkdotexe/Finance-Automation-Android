package com.financeautomation.domain.model

/**
 * All-or-nothing decision for voiding an expense.
 */
sealed interface VoidDecision {
    /**
     * An ordinary expense with no matching debt candidate; voids the expense alone.
     */
    object OrdinaryVoid : VoidDecision

    /**
     * Untouched debt found; voids the expense and the debt together.
     */
    data class VoidBoth(
        val payableId: String,
        val sheetRowIndex: Int? = null,
        val tabName: String? = null,
        /** The later rows a carried debt moved to; they are voided together with it. */
        val carriedCopies: List<com.financeautomation.domain.usecase.ChainRow> = emptyList()
    ) : VoidDecision

    /**
     * Void is blocked: change nothing in the sheet, Room, or the queue.
     */
    data class Block(val reason: BlockReason) : VoidDecision

    enum class BlockReason {
        DEBT_PARTIALLY_OR_FULLY_REPAID,
        DEBT_OFFSET,
        AMBIGUOUS_DEBT_MATCH,
        DEBT_CARRIED_FORWARD,
        /** A friend paid back part of this split, or it was set off against what the owner owed them. */
        RECEIVABLE_PARTLY_SETTLED,
        SHEET_READ_FAILED,
        CARRIED_COPY
    }
}

/**
 * Exception thrown when a void operation is blocked under the all-or-nothing rule.
 */
class VoidBlockedException(
    val reason: VoidDecision.BlockReason,
    val sourceMonth: String? = null,
    override val message: String = if (sourceMonth != null) "This is a carried copy of a debt from $sourceMonth. Void the original entry in $sourceMonth instead." else "Void blocked: ${reason.name}"
) : Exception(message)
