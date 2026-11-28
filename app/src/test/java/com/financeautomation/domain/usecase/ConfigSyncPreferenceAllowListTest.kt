package com.financeautomation.domain.usecase

import com.financeautomation.core.constants.ConfigConstants
import com.financeautomation.core.model.Result
import com.financeautomation.data.remote.GoogleSheetsClient
import com.financeautomation.data.remote.TokenProvider
import com.financeautomation.data.local.ConfigSyncLocalGatewayImpl
import com.financeautomation.data.local.dao.CategoryDao
import com.financeautomation.data.local.dao.CompanionDao
import com.financeautomation.data.local.dao.TripTagDao
import com.financeautomation.data.local.entity.CategoryEntity
import com.financeautomation.data.local.entity.CompanionEntity
import com.financeautomation.data.local.entity.PreferenceEntity
import com.financeautomation.data.local.entity.TripTagEntity
import com.financeautomation.data.repository.ConfigRepositoryImpl
import com.financeautomation.data.repository.PreferencesRepositoryImpl
import com.financeautomation.testutil.FakeConfigSheet
import com.financeautomation.testutil.InMemoryAccountDao
import com.financeautomation.testutil.InMemoryPreferenceDao
import com.financeautomation.testutil.MutableTestClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy
import java.time.Instant

/**
 * Item 15: Synced preference allow-list and local-only row clearing tests.
 * Proves:
 * 1. Every synced key survives push then restore into an empty phone.
 * 2. A local-only key is never pushed (including tombstones).
 * 3. An old local-only row on the sheet is cleared.
 * 4. An unknown row on the sheet is untouched.
 * 5. The local value stays after the next pull.
 */
class ConfigSyncPreferenceAllowListTest {

    private val t0 = Instant.parse("2026-11-20T10:00:00Z")
    private val clock = MutableTestClock(t0)

    private fun mockCategoryDao(): CategoryDao = Proxy.newProxyInstance(
        CategoryDao::class.java.classLoader,
        arrayOf(CategoryDao::class.java)
    ) { _, method, _ ->
        when (method.name) {
            "getDirtyCategories" -> emptyList<CategoryEntity>()
            "getAllCategories" -> emptyList<CategoryEntity>()
            else -> null
        }
    } as CategoryDao

    private fun mockCompanionDao(): CompanionDao = Proxy.newProxyInstance(
        CompanionDao::class.java.classLoader,
        arrayOf(CompanionDao::class.java)
    ) { _, method, _ ->
        when (method.name) {
            "getDirtyCompanions" -> emptyList<CompanionEntity>()
            "getActiveCompanions" -> emptyList<CompanionEntity>()
            else -> null
        }
    } as CompanionDao

    private fun mockTripTagDao(): TripTagDao = Proxy.newProxyInstance(
        TripTagDao::class.java.classLoader,
        arrayOf(TripTagDao::class.java)
    ) { _, method, _ ->
        when (method.name) {
            "getDirtyTripTags" -> emptyList<TripTagEntity>()
            "getAllTripTags" -> emptyList<TripTagEntity>()
            else -> null
        }
    } as TripTagDao

    private fun buildUseCase(sheet: FakeConfigSheet, prefDao: InMemoryPreferenceDao): Pair<SyncConfigUseCase, ConfigSyncLocalGatewayImpl> {
        val accountDao = InMemoryAccountDao()
        val categoryDao = mockCategoryDao()
        val companionDao = mockCompanionDao()
        val tripTagDao = mockTripTagDao()

        val gateway = ConfigSyncLocalGatewayImpl(
            accountDao = accountDao,
            categoryDao = categoryDao,
            companionDao = companionDao,
            tripTagDao = tripTagDao,
            preferenceDao = prefDao,
            ioDispatcher = Dispatchers.Unconfined
        )

        val prefsRepo = PreferencesRepositoryImpl(isTestHeadless = true)
        runBlocking { prefsRepo.setSpreadsheetId("test_sheet_id") }

        val configRepo = ConfigRepositoryImpl(
            googleSheetsClient = sheet.client(),
            ioDispatcher = Dispatchers.Unconfined,
            clock = clock
        )

        val useCase = SyncConfigUseCase(
            configRepository = configRepo,
            localGateway = gateway,
            preferencesRepository = prefsRepo,
            ioDispatcher = Dispatchers.Unconfined
        )

        return Pair(useCase, gateway)
    }

    @Test
    fun everySyncedKeySurvivesPushThenRestoreIntoAnEmptyPhone() = runBlocking {
        val sheet = FakeConfigSheet()
        val phoneAPrefs = InMemoryPreferenceDao()

        // Populate phone A with all synced preferences
        val syncedValues = mapOf(
            "key_default_account" to "HDFC",
            "key_active_trip" to "Goa_2026",
            "key_settle_delay_seconds" to "15",
            "subscription_reminder_time" to "09:30",
            "dismissed_recurring" to "spotify_premium"
        )
        syncedValues.forEach { (k, v) ->
            phoneAPrefs.setPreference(PreferenceEntity(key = k, value = v, updatedAt = t0.toEpochMilli(), dirty = 1))
        }

        val (phoneA, _) = buildUseCase(sheet, phoneAPrefs)
        val pushResult = phoneA.push("test_sheet_id")
        assertTrue("Push must succeed", pushResult is Result.Success)

        // Verify sheet has all 5 synced keys
        for ((k, v) in syncedValues) {
            val rowIndex = sheet.indexOfKey("pref", k)
            assertTrue("Sheet must contain synced key $k", rowIndex >= 0)
            assertEquals("Sheet must contain value for $k", v, sheet.cells[rowIndex][2])
        }

        // Phone B is a brand new empty phone
        val phoneBPrefs = InMemoryPreferenceDao()
        val (phoneB, _) = buildUseCase(sheet, phoneBPrefs)

        val pullResult = phoneB.pull("test_sheet_id")
        assertTrue("Pull must succeed", pullResult is Result.Success)

        // Verify phone B now has all synced keys restored with exact values
        for ((k, expectedVal) in syncedValues) {
            val actual = phoneBPrefs.getPreference(k)
            assertEquals("Phone B must restore $k", expectedVal, actual)
        }
    }

    @Test
    fun aLocalOnlyKeyIsNeverPushed() = runBlocking {
        val sheet = FakeConfigSheet()
        val prefDao = InMemoryPreferenceDao()

        // Set local-only keys as dirty
        val localOnlyEntries = listOf(
            "device_id" to "phone_uuid_12345",
            "key_theme_mode" to "dark",
            "spreadsheet_id" to "private_sheet_id",
            "key_google_email" to "owner@gmail.com",
            "key_dashboard_formula_version_2026" to "v4"
        )
        localOnlyEntries.forEach { (k, v) ->
            prefDao.setPreference(PreferenceEntity(key = k, value = v, updatedAt = t0.toEpochMilli(), dirty = 1))
        }

        val (phone, gateway) = buildUseCase(sheet, prefDao)

        // Also test tombstone for local-only key
        gateway.recordTombstone(ConfigConstants.TYPE_PREF, "device_id", t0.toEpochMilli())

        val pushResult = phone.push("test_sheet_id")
        assertTrue("Push must succeed", pushResult is Result.Success)

        // Verify no local-only key exists anywhere in sheet cells
        for ((k, _) in localOnlyEntries) {
            val idx = sheet.indexOfKey("pref", k)
            assertEquals("Local-only key '$k' must not be on the sheet", -1, idx)
        }
        val tombstoneIdx = sheet.indexOfKey("pref", "tombstone:pref:device_id")
        assertEquals("Tombstone for local-only key must not be on the sheet", -1, tombstoneIdx)
    }

    @Test
    fun anOldLocalOnlyRowIsCleared() = runBlocking {
        val sheet = FakeConfigSheet()
        val prefDao = InMemoryPreferenceDao()

        // Add old local-only rows to the sheet
        val oldTimestamp = t0.minusSeconds(3600).toString()
        sheet.addRow("pref", "device_id", "old_device_secret", "", "", "", oldTimestamp, "old_phone", "")
        sheet.addRow("pref", "key_theme_mode", "light", "", "", "", oldTimestamp, "old_phone", "")
        sheet.addRow("pref", "key_dashboard_formula_version_2026", "v1", "", "", "", oldTimestamp, "old_phone", "")

        val devRowIdx = sheet.indexOfKey("pref", "device_id")
        assertTrue("Row must exist initially", devRowIdx >= 0)

        val (phone, _) = buildUseCase(sheet, prefDao)
        val pushResult = phone.push("test_sheet_id")
        assertTrue("Push must succeed", pushResult is Result.Success)

        // Check that old local-only rows have been cleared on the sheet
        val clearedDevRow = sheet.cells[devRowIdx]
        assertTrue(
            "Old local-only row on sheet must be cleared (empty cells)",
            clearedDevRow.all { it.isBlank() }
        )
    }

    @Test
    fun anUnknownRowIsUntouched() = runBlocking {
        val sheet = FakeConfigSheet()
        val prefDao = InMemoryPreferenceDao()

        // Sheet has an unknown row not recognized by the app
        val customKey = "unknown_custom_setting"
        val customValue = "user_secret_preference"
        val customTimestamp = t0.toString()
        sheet.addRow("pref", customKey, customValue, "", "", "", customTimestamp, "manual", "")

        val unknownIdx = sheet.indexOfKey("pref", customKey)
        assertTrue("Unknown row exists initially", unknownIdx >= 0)

        val (phone, _) = buildUseCase(sheet, prefDao)
        val pushResult = phone.push("test_sheet_id")
        assertTrue("Push must succeed", pushResult is Result.Success)

        // Verify unknown row is still intact and not cleared
        val rowAfter = sheet.cells[unknownIdx]
        assertEquals("Unknown row type must be untouched", "pref", rowAfter[0])
        assertEquals("Unknown row key must be untouched", customKey, rowAfter[1])
        assertEquals("Unknown row value must be untouched", customValue, rowAfter[2])
    }

    @Test
    fun theLocalValueStaysAfterTheNextPull() = runBlocking {
        val sheet = FakeConfigSheet()
        val prefDao = InMemoryPreferenceDao()

        // Local device has private local-only preferences
        prefDao.setPreference(
            PreferenceEntity(key = "device_id", value = "my_local_device_id", updatedAt = t0.toEpochMilli(), dirty = 0)
        )
        prefDao.setPreference(
            PreferenceEntity(key = "key_theme_mode", value = "system", updatedAt = t0.toEpochMilli(), dirty = 0)
        )

        // Sheet has an unknown row and a synced row
        sheet.addRow("pref", "unknown_custom_setting", "something", "", "", "", t0.toString(), "other", "")
        sheet.addRow("pref", "key_default_account", "SBI", "", "", "", t0.toString(), "other", "")

        val (phone, _) = buildUseCase(sheet, prefDao)
        val pullResult = phone.pull("test_sheet_id")
        assertTrue("Pull must succeed", pullResult is Result.Success)

        // Assert local values are preserved completely
        assertEquals("my_local_device_id", prefDao.getPreference("device_id"))
        assertEquals("system", prefDao.getPreference("key_theme_mode"))
        // And synced preference was pulled
        assertEquals("SBI", prefDao.getPreference("key_default_account"))
    }

    @Test
    fun cleanedFlagIsPerSpreadsheetId_secondWorkbookAlsoGetsCleared() = runBlocking {
        val sheet1 = FakeConfigSheet()
        val sheet2 = FakeConfigSheet()
        val prefDao = InMemoryPreferenceDao()

        // Add old local-only rows to both sheets
        val oldTimestamp = t0.minusSeconds(3600).toString()
        sheet1.addRow("pref", "device_id", "old_dev_1", "", "", "", oldTimestamp, "old_phone", "")
        sheet2.addRow("pref", "device_id", "old_dev_2", "", "", "", oldTimestamp, "old_phone", "")

        val devRowIdx1 = sheet1.indexOfKey("pref", "device_id")
        val devRowIdx2 = sheet2.indexOfKey("pref", "device_id")
        assertTrue(devRowIdx1 >= 0)
        assertTrue(devRowIdx2 >= 0)

        val accountDao = InMemoryAccountDao()
        val gateway = ConfigSyncLocalGatewayImpl(
            accountDao = accountDao,
            categoryDao = mockCategoryDao(),
            companionDao = mockCompanionDao(),
            tripTagDao = mockTripTagDao(),
            preferenceDao = prefDao,
            ioDispatcher = Dispatchers.Unconfined
        )
        val prefsRepo = PreferencesRepositoryImpl(isTestHeadless = true)

        val tokenProvider = object : TokenProvider {
            override fun getAccessToken(): String = "token"
            override fun refreshAccessToken(): String = "token"
        }
        val multiInterceptor = Interceptor { chain ->
            val url = java.net.URLDecoder.decode(chain.request().url.toString(), "UTF-8")
            if (url.contains("sheet_2")) sheet2.respond(chain) else sheet1.respond(chain)
        }
        val multiClient = GoogleSheetsClient(
            OkHttpClient.Builder().addInterceptor(multiInterceptor).build(),
            tokenProvider
        )

        val configRepo = ConfigRepositoryImpl(
            googleSheetsClient = multiClient,
            ioDispatcher = Dispatchers.Unconfined,
            clock = clock
        )
        val phone = SyncConfigUseCase(
            configRepository = configRepo,
            localGateway = gateway,
            preferencesRepository = prefsRepo,
            ioDispatcher = Dispatchers.Unconfined
        )

        // Push to sheet 1
        val res1 = phone.push("sheet_1")
        assertTrue(res1 is Result.Success)
        assertTrue("Sheet 1 local row cleared", sheet1.cells[devRowIdx1].all { it.isBlank() })

        // Push to sheet 2 (even though local gateway is clean, sheet_2 must be cleared because flag is per-sheet!)
        val res2 = phone.push("sheet_2")
        assertTrue(res2 is Result.Success)
        assertTrue("Sheet 2 local row cleared", sheet2.cells[devRowIdx2].all { it.isBlank() })

        // Subsequent pushes to sheet_1 and sheet_2 do no reads
        val readCount1 = sheet1.readRanges.size
        val readCount2 = sheet2.readRanges.size
        phone.push("sheet_1")
        phone.push("sheet_2")
        assertEquals(readCount1, sheet1.readRanges.size)
        assertEquals(readCount2, sheet2.readRanges.size)
    }

    @Test
    fun failedBatchClearValuesSurfacesErrorAndLeavesCleanedFlagUnset() = runBlocking {
        val sheet = FakeConfigSheet()
        val prefDao = InMemoryPreferenceDao()
        val oldTimestamp = t0.minusSeconds(3600).toString()
        sheet.addRow("pref", "device_id", "old_dev", "", "", "", oldTimestamp, "old_phone", "")

        val accountDao = InMemoryAccountDao()
        val gateway = ConfigSyncLocalGatewayImpl(
            accountDao = accountDao,
            categoryDao = mockCategoryDao(),
            companionDao = mockCompanionDao(),
            tripTagDao = mockTripTagDao(),
            preferenceDao = prefDao,
            ioDispatcher = Dispatchers.Unconfined
        )
        val prefsRepo = PreferencesRepositoryImpl(isTestHeadless = true)
        val configRepo = ConfigRepositoryImpl(
            googleSheetsClient = sheet.client(),
            ioDispatcher = Dispatchers.Unconfined,
            clock = clock
        )
        val phone = SyncConfigUseCase(
            configRepository = configRepo,
            localGateway = gateway,
            preferencesRepository = prefsRepo,
            ioDispatcher = Dispatchers.Unconfined
        )

        sheet.failBatchClear = true
        val pushErr = phone.push("test_sheet_id")
        assertTrue("Failed batchClearValues must surface as error", pushErr is Result.Error)
        assertEquals("Flag must remain unset when clear fails", null, prefsRepo.getPreference("config_local_only_cleaned_test_sheet_id"))

        // When fault is resolved, next push succeeds and sets the flag
        sheet.failBatchClear = false
        val pushOk = phone.push("test_sheet_id")
        assertTrue("Next push must succeed", pushOk is Result.Success)
        assertEquals("Flag is set after successful clear", "true", prefsRepo.getPreference("config_local_only_cleaned_test_sheet_id"))
    }
}
