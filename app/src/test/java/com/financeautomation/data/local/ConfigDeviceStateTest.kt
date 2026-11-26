package com.financeautomation.data.local

import com.financeautomation.data.account.AccountSwitchGuard
import com.financeautomation.data.local.dao.AccountDao
import com.financeautomation.data.local.dao.CategoryDao
import com.financeautomation.data.local.dao.CompanionDao
import com.financeautomation.data.local.dao.TripTagDao
import com.financeautomation.data.local.entity.PreferenceEntity
import com.financeautomation.data.remote.SubscriptionsSheetSyncCoordinator
import com.financeautomation.data.remote.TripsSheetSyncCoordinator
import com.financeautomation.data.repository.SettledInflowMarker
import com.financeautomation.domain.repository.PreferencesRepository
import com.financeautomation.domain.usecase.RegenerateDashboardUseCase
import com.financeautomation.testutil.InMemoryPreferenceDao
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import java.lang.reflect.Proxy

/** What this device notes about itself is never written to the Config tab, also when everything is pushed. */
class ConfigDeviceStateTest {

    private val preferenceDao = InMemoryPreferenceDao()

    /** A table with no rows. */
    private fun <T> emptyDao(type: Class<T>): T = type.cast(
        Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, _ ->
            if (method.name.startsWith("get")) emptyList<Any>() else throw UnsupportedOperationException(method.name)
        }
    )!!

    private val gateway = ConfigSyncLocalGatewayImpl(
        accountDao = emptyDao(AccountDao::class.java),
        categoryDao = emptyDao(CategoryDao::class.java),
        companionDao = emptyDao(CompanionDao::class.java),
        tripTagDao = emptyDao(TripTagDao::class.java),
        preferenceDao = preferenceDao,
        ioDispatcher = Dispatchers.Unconfined
    )

    private val deviceState = listOf(
        RegenerateDashboardUseCase.versionKey("sheet_a"),
        PreferencesRepository.keyConfigPullPending("sheet_a"),
        PreferencesRepository.keyLastWorkbookVerifiedDate(2026),
        PreferencesRepository.KEY_LAST_RUN_VERSION_CODE,
        PreferencesRepository.KEY_LEDGER_CONFIRMED_WORKBOOK_ID,
        PreferencesRepository.KEY_SHEET_PRUNED_PENDING_COUNT,
        PreferencesRepository.KEY_SHEET_MANY_MISSING_FLAG,
        PreferencesRepository.KEY_CARRY_DONE_MONTH,
        PreferencesRepository.KEY_CARRY_YEAR_OPENED,
        PreferencesRepository.KEY_VOID_BLOCKED_NOTICE,
        PreferencesRepository.KEY_SPREADSHEET_TITLE,
        AccountSwitchGuard.KEY_LEDGER_OWNER,
        AccountSwitchGuard.KEY_LAST_EMAIL,
        SettledInflowMarker.key("cred_one"),
        TripsSheetSyncCoordinator.PREFIX_TRIP_BASE_HASH + "trip_one",
        SubscriptionsSheetSyncCoordinator.PREFIX_SUB_BASE_HASH + "sub_one"
    )

    private suspend fun seed(key: String, dirty: Int) =
        preferenceDao.setPreference(PreferenceEntity(key, "value", updatedAt = 1L, dirty = dirty))

    private suspend fun pushed(): Set<String> = gateway.getDirtySnapshot().preferences.map { it.key }.toSet()

    @Test
    fun aFullPushLeavesDeviceStateOut() = runBlocking {
        deviceState.forEach { seed(it, dirty = 0) }
        seed(PreferencesRepository.KEY_DEFAULT_ACCOUNT, dirty = 0)

        gateway.markAllLocalItemsDirty()

        assertEquals(setOf(PreferencesRepository.KEY_DEFAULT_ACCOUNT), pushed())
    }

    @Test
    fun deviceStateAlreadyMarkedForPushingIsNotPushed() = runBlocking {
        deviceState.forEach { seed(it, dirty = 1) }
        seed(PreferencesRepository.KEY_ACTIVE_TRIP, dirty = 1)

        assertEquals(setOf(PreferencesRepository.KEY_ACTIVE_TRIP), pushed())
    }
}
