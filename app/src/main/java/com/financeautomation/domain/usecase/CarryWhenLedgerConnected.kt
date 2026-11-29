package com.financeautomation.domain.usecase

import com.financeautomation.domain.repository.PreferencesRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged

/**
 * The daily monthly carry does nothing before sign in, and its next run can be a day away. So the first time an
 * account and its workbook become connected, on a new install, after signing in again, after an account switch or
 * on a new workbook, one run is asked for right away. Later starts of a connected app ask for nothing.
 */
class CarryWhenLedgerConnected(
    private val preferencesRepository: PreferencesRepository,
    private val requestCarry: () -> Unit
) {

    /** Watches the connection for as long as the caller collects. */
    suspend fun watch(email: Flow<String?>, spreadsheetId: Flow<String?>) {
        combine(email, spreadsheetId) { account, workbook ->
            if (account.isNullOrBlank() || workbook.isNullOrBlank()) null else "$account/$workbook"
        }.distinctUntilChanged().collect { connection ->
            val asked = preferencesRepository.getPreference(KEY_CONNECTION)
            if (connection == asked) return@collect
            // Signed out or no workbook: forget the connection, so that connecting again asks again
            if (connection != null) requestCarry()
            preferencesRepository.setPreference(KEY_CONNECTION, connection, isDirty = false)
        }
    }

    companion object {
        const val KEY_CONNECTION: String = "carry_asked_for_connection"
    }
}
