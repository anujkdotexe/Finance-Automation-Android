package com.financeautomation.data.repository

import com.financeautomation.core.utils.Diagnostics
import com.financeautomation.data.local.dao.CategoryDao
import com.financeautomation.data.local.entity.CategoryEntity
import com.financeautomation.data.remote.ConfigSyncCoordinator
import com.financeautomation.domain.model.Category
import com.financeautomation.domain.repository.CategoryRepository
import com.financeautomation.domain.repository.ConfigSyncLocalGateway
import com.financeautomation.domain.repository.recordRename
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

/**
 * Implementation of [CategoryRepository] backed by Room SQLite [CategoryDao]
 * or a suspend DAO provider for main-thread safety.
 */
class CategoryRepositoryImpl(
    private val categoryDao: CategoryDao? = null,
    private val categoryDaoProvider: (suspend () -> CategoryDao)? = null,
    private val configSyncCoordinatorProvider: (() -> ConfigSyncCoordinator)? = null,
    private val localGatewayProvider: (() -> ConfigSyncLocalGateway)? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) : CategoryRepository {

    constructor(
        categoryDao: CategoryDao,
        configSyncCoordinator: ConfigSyncCoordinator? = null,
        localGateway: ConfigSyncLocalGateway? = null,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO
    ) : this(
        categoryDao = categoryDao,
        categoryDaoProvider = null,
        configSyncCoordinatorProvider = configSyncCoordinator?.let { { it } },
        localGatewayProvider = localGateway?.let { { it } },
        ioDispatcher = ioDispatcher
    )

    private val configSyncCoordinator: ConfigSyncCoordinator?
        get() = configSyncCoordinatorProvider?.invoke()

    private val localGateway: ConfigSyncLocalGateway?
        get() = localGatewayProvider?.invoke() ?: configSyncCoordinator?.localGateway

    private suspend fun resolveDao(): CategoryDao =
        categoryDao ?: categoryDaoProvider?.invoke()
            ?: throw IllegalStateException("CategoryDao or provider must be supplied")

    override fun getCategories(includeArchived: Boolean): Flow<List<Category>> = flow {
        val dao = resolveDao()
        val baseFlow = if (includeArchived) {
            dao.getCategoriesFlow()
        } else {
            dao.getActiveCategoriesFlow()
        }
        emitAll(baseFlow.map { entities -> entities.map { it.toDomain() } })
    }.flowOn(ioDispatcher)

    override suspend fun getAllCategories(includeArchived: Boolean): List<Category> = withContext(ioDispatcher) {
        val dao = resolveDao()
        val entities = if (includeArchived) {
            dao.getAllCategories()
        } else {
            dao.getActiveCategories()
        }
        entities.map { it.toDomain() }
    }

    override suspend fun getActiveCategories(): List<Category> = withContext(ioDispatcher) {
        resolveDao().getActiveCategories().map { it.toDomain() }
    }

    override suspend fun getCategoryById(id: String): Category? = withContext(ioDispatcher) {
        resolveDao().getById(id)?.toDomain()
    }

    override suspend fun getCategoryByName(name: String): Category? = withContext(ioDispatcher) {
        resolveDao().getByName(name)?.toDomain()
    }

    override suspend fun insertCategory(category: Category): Unit = withContext(ioDispatcher) {
        localGateway?.clearTombstone(com.financeautomation.core.constants.ConfigConstants.TYPE_CATEGORY, category.name)
        resolveDao().insert(CategoryEntity.fromDomain(category))
        configSyncCoordinator?.schedulePush()
    }

    override suspend fun updateCategory(category: Category): Unit = withContext(ioDispatcher) {
        val dao = resolveDao()
        val before = dao.getById(category.id)?.name
        if (before != null) {
            localGateway?.recordRename(
                com.financeautomation.core.constants.ConfigConstants.TYPE_CATEGORY, before, category.name,
                System.currentTimeMillis()
            )
        }
        dao.update(CategoryEntity.fromDomain(category))
        configSyncCoordinator?.schedulePush()
    }

    override suspend fun setExcludedFromLivingBurn(id: String, excluded: Boolean): Unit = withContext(ioDispatcher) {
        resolveDao().setExcludedFromLivingBurn(id, excluded)
        configSyncCoordinator?.schedulePush()
    }

    override suspend fun archiveCategory(id: String): Unit = withContext(ioDispatcher) {
        resolveDao().archiveCategory(id)
        configSyncCoordinator?.schedulePush()
    }

    override suspend fun unarchiveCategory(id: String): Unit = withContext(ioDispatcher) {
        resolveDao().unarchiveCategory(id)
        configSyncCoordinator?.schedulePush()
    }

    override suspend fun deleteCategory(id: String): Unit = withContext(ioDispatcher) {
        val dao = resolveDao()
        val cat = dao.getById(id)
        val gateway = localGateway
        val now = System.currentTimeMillis()
        if (cat != null) {
            if (gateway != null) {
                gateway.recordTombstone(
                    com.financeautomation.core.constants.ConfigConstants.TYPE_CATEGORY,
                    cat.name,
                    now
                )
            } else {
                Diagnostics.record("CategoryRepositoryImpl", "tombstone_skipped: no gateway or coordinator")
            }
        }
        dao.deleteById(id)
        configSyncCoordinator?.schedulePush()
    }

    override suspend fun reorderCategories(categoryIds: List<String>): Unit = withContext(ioDispatcher) {
        val dao = resolveDao()
        categoryIds.forEachIndexed { index, id ->
            dao.updateDisplayOrder(id, index)
        }
        configSyncCoordinator?.schedulePush()
    }
}
