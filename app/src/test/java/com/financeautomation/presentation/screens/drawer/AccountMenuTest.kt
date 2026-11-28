package com.financeautomation.presentation.screens.drawer

import com.financeautomation.presentation.screens.drawer.AccountMenuAction.ARCHIVE
import com.financeautomation.presentation.screens.drawer.AccountMenuAction.DELETE
import com.financeautomation.presentation.screens.drawer.AccountMenuAction.RENAME
import com.financeautomation.presentation.screens.drawer.AccountMenuAction.SET_DEFAULT
import com.financeautomation.presentation.screens.drawer.AccountMenuAction.SYSTEM_LOCKED
import org.junit.Assert.assertEquals
import org.junit.Test

class AccountMenuTest {

    @Test
    fun aBuiltInAccountThatIsNotTheDefaultCanBeMadeTheDefault() {
        assertEquals(
            listOf(SET_DEFAULT, SYSTEM_LOCKED),
            accountMenuActions(isLocked = true, isDefault = false, transactionCount = 3)
        )
    }

    @Test
    fun theOtherMenusAreAsBefore() {
        assertEquals(listOf(SYSTEM_LOCKED), accountMenuActions(isLocked = true, isDefault = true, transactionCount = 0))
        assertEquals(listOf(RENAME), accountMenuActions(isLocked = false, isDefault = true, transactionCount = 0))
        assertEquals(
            listOf(SET_DEFAULT, RENAME, ARCHIVE, DELETE),
            accountMenuActions(isLocked = false, isDefault = false, transactionCount = 0)
        )
        assertEquals(
            listOf(SET_DEFAULT, RENAME, ARCHIVE),
            accountMenuActions(isLocked = false, isDefault = false, transactionCount = 2)
        )
    }
}
