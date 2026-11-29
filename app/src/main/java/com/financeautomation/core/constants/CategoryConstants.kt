package com.financeautomation.core.constants

/**
 * Standard categories, accounts, and category normalization rules.
 * Strictly enforces plural "Savings" for all asset allocations, investments, and SIPs.
 */
object CategoryConstants {

    const val CATEGORY_FOOD_AND_DRINK: String = "Food & Drink"
    const val CATEGORY_GROCERIES: String = "Groceries"
    const val CATEGORY_TRANSIT: String = "Transit"
    const val CATEGORY_SUBSCRIPTIONS: String = "Subscriptions"
    const val CATEGORY_SHOPPING: String = "Shopping"
    const val CATEGORY_TRIP_TRAVEL: String = "Trip/Travel"
    const val CATEGORY_HEALTH: String = "Health"
    const val CATEGORY_FAMILY: String = "Family"
    const val CATEGORY_SAVINGS: String = "Savings"
    const val CATEGORY_OTHER: String = "Other"
    const val CATEGORY_REFUND: String = "Refund"

    /** The colour a built in category starts with, so a new install does not show them all alike. */
    fun defaultColorName(name: String): String = when (name.trim().lowercase()) {
        "food & drink" -> "Amber"
        "groceries" -> "Emerald"
        "transit" -> "Sky"
        "subscriptions" -> "Purple"
        "shopping" -> "Rose"
        "trip/travel" -> "Cyan"
        "family" -> "Indigo"
        "savings" -> "Lime"
        "other", "transfer" -> "Slate"
        else -> "Teal"
    }

    val DEFAULT_CATEGORIES: List<String> = listOf(
        CATEGORY_FOOD_AND_DRINK,
        CATEGORY_GROCERIES,
        CATEGORY_TRANSIT,
        CATEGORY_SUBSCRIPTIONS,
        CATEGORY_SHOPPING,
        CATEGORY_TRIP_TRAVEL,
        CATEGORY_HEALTH,
        CATEGORY_FAMILY,
        CATEGORY_SAVINGS,
        CATEGORY_OTHER
    )

    const val CATEGORY_TRANSFER: String = "Transfer"

    /** Categories the sheet may not rename, archive or delete: Savings and Transfer have their own burn rule, Subscriptions drives the KPI, Other is the fallback. */
    val PROTECTED_CATEGORIES: Set<String> = setOf(CATEGORY_SAVINGS, CATEGORY_TRANSFER, CATEGORY_OTHER, CATEGORY_SUBSCRIPTIONS)

    fun isProtectedCategory(name: String): Boolean = PROTECTED_CATEGORIES.any { it.equals(name.trim(), ignoreCase = true) }

    const val ACCOUNT_CASH: String = "Cash"
    const val ACCOUNT_OTHER: String = "Other"

    val DEFAULT_ACCOUNTS: List<String> = listOf(
        ACCOUNT_CASH,
        ACCOUNT_OTHER
    )

    /** Accounts the sheet may not archive or delete: the app itself refuses to delete Cash and Other. */
    val PROTECTED_ACCOUNTS: Set<String> = setOf(ACCOUNT_CASH, ACCOUNT_OTHER)

    fun isProtectedAccount(name: String): Boolean = PROTECTED_ACCOUNTS.any { it.equals(name.trim(), ignoreCase = true) }

    /**
     * Normalizes category name according to master ledger rules.
     * Normalizes singular "Saving" and plural "Savings" to plural "Savings".
     * Maps investments, mutual funds, and SIPs strictly to plural "Savings".
     */
    fun normalizeCategory(categoryName: String): String {
        val trimmed = categoryName.trim()
        val lower = trimmed.lowercase()
        return when (lower) {
            "saving", "savings", "investment", "sip", "mutual fund" -> CATEGORY_SAVINGS
            else -> trimmed
        }
    }
}
