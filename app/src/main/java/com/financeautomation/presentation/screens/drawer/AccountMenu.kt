package com.financeautomation.presentation.screens.drawer

/** The entries of one account's menu on the Accounts screen, in the order shown. */
enum class AccountMenuAction { SET_DEFAULT, SYSTEM_LOCKED, RENAME, ARCHIVE, DELETE }

/**
 * A built in account cannot be renamed, archived or deleted, but it can be made the default again. The default
 * account cannot be archived or deleted, and an account with entries cannot be deleted.
 */
fun accountMenuActions(isLocked: Boolean, isDefault: Boolean, transactionCount: Int): List<AccountMenuAction> =
    buildList {
        if (!isDefault) add(AccountMenuAction.SET_DEFAULT)
        if (isLocked) {
            add(AccountMenuAction.SYSTEM_LOCKED)
        } else {
            add(AccountMenuAction.RENAME)
            if (!isDefault) {
                add(AccountMenuAction.ARCHIVE)
                if (transactionCount == 0) add(AccountMenuAction.DELETE)
            }
        }
    }
