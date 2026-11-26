package com.financeautomation.domain.usecase

import com.financeautomation.domain.repository.PreferencesRepository

/**
 * Opening the app does not by itself read the ledger: that happens after queued work, on the periodic sync or on a
 * pull to refresh. A new build can understand the sheet differently, so its first start asks for one sync right away.
 * That sync reads the sheet, and resolving the workbook for it makes any one time upgrade.
 */
class FirstOpenAfterUpdate(
    private val preferencesRepository: PreferencesRepository,
    private val versionCode: Int,
    private val requestSync: () -> Unit
) {

    /** True when this was the first start of this build. Noted only once the sync was asked for. */
    suspend fun run(): Boolean {
        val key = PreferencesRepository.KEY_LAST_RUN_VERSION_CODE
        if (preferencesRepository.getPreference(key) == versionCode.toString()) return false
        requestSync()
        preferencesRepository.setPreference(key, versionCode.toString(), isDirty = false)
        return true
    }
}
