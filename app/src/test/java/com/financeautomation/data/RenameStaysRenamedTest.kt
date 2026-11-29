package com.financeautomation.data

import com.financeautomation.core.model.Result
import com.financeautomation.data.local.ConfigSyncLocalGatewayImpl
import com.financeautomation.data.local.dao.AccountDao
import com.financeautomation.data.local.dao.CategoryDao
import com.financeautomation.data.local.dao.CompanionDao
import com.financeautomation.data.local.dao.TripTagDao
import com.financeautomation.data.local.entity.CategoryEntity
import com.financeautomation.data.local.entity.CompanionEntity
import com.financeautomation.data.repository.AccountRepositoryImpl
import com.financeautomation.data.repository.CategoryRepositoryImpl
import com.financeautomation.data.repository.ConfigRepositoryImpl
import com.financeautomation.data.repository.PeopleRepositoryImpl
import com.financeautomation.domain.model.Account
import com.financeautomation.domain.model.Category
import com.financeautomation.domain.model.Companion
import com.financeautomation.domain.repository.PreferencesRepository
import com.financeautomation.domain.usecase.SyncConfigUseCase
import com.financeautomation.testutil.FakeConfigSheet
import com.financeautomation.testutil.InMemoryAccountDao
import com.financeautomation.testutil.InMemoryPreferenceDao
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

/**
 * The settings tab of the sheet is keyed by name. A renamed or deleted item must not come back under its old name,
 * whether the settings are read after the change reached the sheet or before it did. Real repositories, the real
 * local gateway, settings sync and Sheets client over an in-memory settings tab.
 */
class RenameStaysRenamedTest {

    /** The shared in-memory table, reporting unsent rows as the real query does. */
    private class Accounts(val table: InMemoryAccountDao = InMemoryAccountDao()) : AccountDao by table {
        override suspend fun getDirtyAccounts() = table.accounts.values.filter { it.dirty == 1 }
        override suspend fun markClean(ids: List<String>) {
            ids.forEach { id -> table.accounts[id]?.let { table.accounts[id] = it.copy(dirty = 0) } }
        }
    }

    private class Categories : CategoryDao {
        val rows = linkedMapOf<String, CategoryEntity>()
        override fun getCategoriesFlow() = flowOf(rows.values.toList())
        override fun getActiveCategoriesFlow() = flowOf(rows.values.filter { !it.isArchived })
        override suspend fun getAllCategories() = rows.values.toList()
        override suspend fun getActiveCategories() = rows.values.filter { !it.isArchived }
        override suspend fun getById(id: String) = rows[id]
        override suspend fun getByName(name: String) = rows.values.firstOrNull { it.name.equals(name, ignoreCase = true) }
        override suspend fun count() = rows.size
        override suspend fun insert(category: CategoryEntity) { rows[category.id] = category }
        override suspend fun insertAll(categories: List<CategoryEntity>) { categories.forEach { insert(it) } }
        override suspend fun update(category: CategoryEntity) { rows[category.id] = category }
        override suspend fun delete(category: CategoryEntity) { rows.remove(category.id) }
        override suspend fun deleteById(id: String) { rows.remove(id) }
        override suspend fun setExcludedFromLivingBurn(id: String, excluded: Boolean, updatedAt: Long) = Unit
        override suspend fun archiveCategory(id: String, updatedAt: Long) = Unit
        override suspend fun unarchiveCategory(id: String, updatedAt: Long) = Unit
        override suspend fun updateName(id: String, name: String, updatedAt: Long) {
            rows[id]?.let { rows[id] = it.copy(name = name, updatedAt = updatedAt, dirty = 1) }
        }
        override suspend fun updateDisplayOrder(id: String, displayOrder: Int, updatedAt: Long) = Unit
        override suspend fun getDirtyCategories() = rows.values.filter { it.dirty == 1 }
        override suspend fun markClean(ids: List<String>) { ids.forEach { id -> rows[id]?.let { rows[id] = it.copy(dirty = 0) } } }
    }

    private class Friends : CompanionDao {
        val rows = linkedMapOf<String, CompanionEntity>()
        override fun getCompanionsFlow() = flowOf(rows.values.toList())
        override suspend fun getById(id: String) = rows[id]
        override suspend fun getByName(name: String) = rows.values.firstOrNull { it.name.equals(name, ignoreCase = true) }
        override suspend fun getSelectedCompanions() = rows.values.filter { it.isSelected }
        override suspend fun count() = rows.size
        override suspend fun insert(companion: CompanionEntity) { rows[companion.id] = companion }
        override suspend fun insertAll(companions: List<CompanionEntity>) { companions.forEach { insert(it) } }
        override suspend fun update(companion: CompanionEntity) { rows[companion.id] = companion }
        override suspend fun delete(companion: CompanionEntity) { rows.remove(companion.id) }
        override suspend fun deleteById(id: String) { rows.remove(id) }
        override fun getActiveCompanionsFlow() = flowOf(rows.values.filter { !it.isArchived })
        override suspend fun getActiveCompanions() = rows.values.filter { !it.isArchived }
        override suspend fun archiveCompanion(id: String, updatedAt: Long) = Unit
        override suspend fun unarchiveCompanion(id: String, updatedAt: Long) = Unit
        override suspend fun updateName(id: String, name: String, updatedAt: Long) {
            rows[id]?.let { rows[id] = it.copy(name = name, updatedAt = updatedAt, dirty = 1) }
        }
        override suspend fun getDirtyCompanions() = rows.values.filter { it.dirty == 1 }
        override suspend fun markClean(ids: List<String>) { ids.forEach { id -> rows[id]?.let { rows[id] = it.copy(dirty = 0) } } }
    }

    private val noTrips = Proxy.newProxyInstance(
        TripTagDao::class.java.classLoader, arrayOf(TripTagDao::class.java)
    ) { _, method, _ -> if (method.name.startsWith("get")) emptyList<Any>() else Unit } as TripTagDao

    private val saved = mutableMapOf<String, String?>()
    private val prefs = Proxy.newProxyInstance(
        PreferencesRepository::class.java.classLoader, arrayOf(PreferencesRepository::class.java)
    ) { _, method, args ->
        when (method.name) {
            "getSpreadsheetIdSync" -> "sheet"
            "getOrCreateDeviceId" -> "device"
            "getPreference" -> saved[args!![0] as String]
            "setPreference" -> { saved[args!![0] as String] = args[1] as String?; null }
            else -> null
        }
    } as PreferencesRepository

    private val accountDao = Accounts()
    private val categoryDao = Categories()
    private val friendDao = Friends()
    private val gateway = ConfigSyncLocalGatewayImpl(
        accountDao = accountDao, categoryDao = categoryDao, companionDao = friendDao, tripTagDao = noTrips,
        preferenceDao = InMemoryPreferenceDao(), ioDispatcher = Dispatchers.Unconfined
    )
    private val sheet = FakeConfigSheet()
    private val settings = SyncConfigUseCase(
        ConfigRepositoryImpl(sheet.client(), Dispatchers.Unconfined), gateway, prefs, ioDispatcher = Dispatchers.Unconfined
    )
    private val accounts = AccountRepositoryImpl(accountDao = accountDao, localGateway = gateway, ioDispatcher = Dispatchers.Unconfined)
    private val categories = CategoryRepositoryImpl(categoryDao = categoryDao, localGateway = gateway, ioDispatcher = Dispatchers.Unconfined)
    private val friends = PeopleRepositoryImpl(companionDao = friendDao, localGateway = gateway, ioDispatcher = Dispatchers.Unconfined)

    private suspend fun push() {
        val result = settings.push()
        assertTrue("push: $result", result is Result.Success)
        pause()
    }

    private suspend fun pull() {
        val result = settings.pull()
        assertTrue("pull: $result", result is Result.Success)
    }

    /** Two changes never share a millisecond, as on a phone. */
    private fun pause() = Thread.sleep(5)

    private fun accountNames() = accountDao.table.accounts.values.filter { !it.isArchived }.map { it.name }.sorted()

    private suspend fun addAccount(name: String) {
        accounts.insertAccount(Account(id = "acc_t", name = name))
        push()
    }

    private suspend fun renameAccount(to: String) {
        accounts.updateAccount(accountDao.getById("acc_t")!!.toDomain().copy(name = to))
        pause()
    }

    @Test
    fun aRenamedAccountStaysRenamedAfterTheSettingsAreReadBack() = runBlocking {
        addAccount("T Bank1234")
        renameAccount("T Bank")
        push()
        pull()

        assertEquals(listOf("T Bank"), accountNames())
    }

    @Test
    fun readingTheSettingsBeforeTheRenameIsSentDoesNotBringTheOldNameBack() = runBlocking {
        addAccount("T Bank1234")
        renameAccount("T Bank")
        pull()

        assertEquals(listOf("T Bank"), accountNames())
    }

    @Test
    fun renamingAndRenamingBackKeepsTheOneAccount() = runBlocking {
        addAccount("T Bank")
        renameAccount("T Other Name")
        renameAccount("T Bank")
        push()
        pull()

        assertEquals(listOf("T Bank"), accountNames())
    }

    @Test
    fun changingOnlyTheCaseOfANameKeepsTheAccount() = runBlocking {
        addAccount("t bank")
        renameAccount("T Bank")
        push()
        pull()

        assertEquals(listOf("T Bank"), accountNames())
    }

    @Test
    fun aDeletedAccountStaysDeletedWhenTheSettingsAreReadFirst() = runBlocking {
        addAccount("T Bank")
        accounts.deleteAccount("acc_t")
        pull()

        assertEquals(emptyList<String>(), accountNames())
    }

    @Test
    fun aRenamedCategoryStaysRenamed() = runBlocking {
        categories.insertCategory(Category(id = "cat_t", name = "T Cat"))
        push()
        categories.updateCategory(categoryDao.getById("cat_t")!!.toDomain().copy(name = "T Dog"))
        pause()
        pull()
        push()
        pull()

        assertEquals(listOf("T Dog"), categoryDao.rows.values.map { it.name })
    }

    @Test
    fun aRenamedFriendIsNotListedTwice() = runBlocking {
        friends.insertCompanion(Companion(id = "friend_t", name = "T-Old"))
        push()
        friends.updateCompanionName("friend_t", "T-New")
        pause()
        pull()
        push()
        pull()

        assertEquals(listOf("T-New"), friendDao.rows.values.map { it.name })
    }
}
