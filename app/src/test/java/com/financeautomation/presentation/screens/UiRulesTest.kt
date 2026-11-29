package com.financeautomation.presentation.screens

import androidx.compose.ui.graphics.Color
import com.financeautomation.core.constants.CategoryConstants
import com.financeautomation.domain.usecase.InsightsSlice
import com.financeautomation.domain.model.Category
import com.financeautomation.presentation.overlay.FlowAuthGate
import com.financeautomation.presentation.overlay.OverlayFlowScreen
import com.financeautomation.presentation.screens.drawer.isAlwaysLeftOutOfBurn
import com.financeautomation.presentation.ui.EntryIntentValidator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UiRulesTest {

    @Test
    fun onlySavingsAndTransferAreAlwaysLeftOut() {
        assertTrue(isAlwaysLeftOutOfBurn("Savings"))
        assertTrue(isAlwaysLeftOutOfBurn("Transfer"))
        assertFalse(isAlwaysLeftOutOfBurn("Other"))
        assertFalse(isAlwaysLeftOutOfBurn("Subscriptions"))
    }

    @Test
    fun slicesSavedWithOneColourAreStillToldApart() {
        val names = listOf("Other", "Trip/Travel", "Food & Drink", "Shopping", "Groceries", "Health")
        val categories = names.mapIndexed { i, name -> Category(id = "c$i", name = name, iconName = "Teal") }
        val slices = names.map { InsightsSlice(category = it, amount = 100.0, percent = 10.0, isOther = false) }

        val colors = sliceColors(listOf(Color.Red, Color.Blue), slices, categories, isDark = true)

        assertEquals(names.size, colors.distinct().size)
    }

    @Test
    fun friendSettledOpensTheIncomeFormAsAFriendSettlement() {
        assertEquals(OverlayFlowScreen.INCOME_RETURN, FlowAuthGate.resolveScreen("FRIEND_SETTLED"))
        assertTrue(FlowAuthGate.startsAsFriendSettlement("FRIEND_SETTLED"))
        assertFalse(FlowAuthGate.startsAsFriendSettlement("INCOME"))
        assertEquals("FRIEND_SETTLED", EntryIntentValidator.validateFlow("friend_settled"))
    }

    @Test
    fun builtInCategoriesDoNotAllStartAlike() {
        val colors = CategoryConstants.DEFAULT_CATEGORIES.map { CategoryConstants.defaultColorName(it) }
        assertTrue("only $colors", colors.distinct().size >= 7)
    }
}
