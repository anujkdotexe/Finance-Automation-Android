package com.financeautomation.data.remote

import com.financeautomation.domain.model.Subscription
import com.financeautomation.domain.model.SubscriptionFrequency
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * A subscription payment is saved as an expense under the subscription's own category, so the sheet's paid totals
 * and last paid date must count that category.
 */
class SubscriptionPaidCategoryTest {

    private fun countedCategories(category: String): List<String> {
        val row = SheetProvisioner.buildSubscriptionRowValues(
            sub = Subscription(
                id = "sub_t", name = "T Gym", amount = 40.0, frequency = SubscriptionFrequency.MONTHLY,
                anchorEpochDay = 20000L, account = "Cash", category = category
            ),
            row1BasedIndex = 4,
            year = 2026
        )
        // Columns J, K, L and N: paid this month, paid this year, last paid date, paid in total
        return listOf(9, 10, 11, 13).map { index ->
            val criteria = Regex("""'!F4:F"\), "((?:[^"]|"")*)"""").findAll(row[index].toString())
                .map { it.groupValues[1] }.toSet()
            criteria.joinToString()
        }
    }

    @Test
    fun thePaymentsAreCountedUnderTheSubscriptionsOwnCategory() {
        assertEquals(List(4) { "Health, Subscriptions" }, countedCategories("Health"))
    }

    @Test
    fun theDefaultCategoryIsStillCounted() {
        assertEquals(List(4) { "Subscriptions" }, countedCategories("Subscriptions"))
        assertEquals(List(4) { "Subscriptions" }, countedCategories(""))
    }

    @Test
    fun aQuoteInACategoryNameCannotBreakTheFormula() {
        assertEquals(List(4) { "My \"\"fun\"\" money, Subscriptions" }, countedCategories("My \"fun\" money"))
    }
}
