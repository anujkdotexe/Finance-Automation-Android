package com.financeautomation.data.remote

import com.financeautomation.core.model.Result
import com.financeautomation.core.utils.Diagnostics
import com.financeautomation.core.utils.safeCall
import com.financeautomation.data.local.dao.SyncQueueDao
import com.financeautomation.data.local.entity.SyncQueueEntity
import com.financeautomation.domain.repository.ConfigSyncLocalGateway
import com.financeautomation.domain.repository.PreferencesRepository
import com.financeautomation.domain.usecase.SyncConfigUseCase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Application-scoped coordinator that debounces settings edits by ~3 seconds
 * and enqueues a durable OP_CONFIG_PUSH into sync_queue so that settings pushes
 * are offline-resilient, retried on transport failure up to the cap, and never lost.
 */
class ConfigSyncCoordinator(
    private val syncConfigUseCase: SyncConfigUseCase,
    private val syncQueueDao: SyncQueueDao? = null,
    private val syncQueueDaoProvider: (suspend () -> SyncQueueDao)? = null,
    val localGateway: ConfigSyncLocalGateway,
    private val applicationScope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val subscriptionsSheetSyncCoordinatorProvider: (() -> SubscriptionsSheetSyncCoordinator)? = null,
    private val tripsSheetSyncCoordinatorProvider: (() -> TripsSheetSyncCoordinator)? = null,
    private val preferencesRepository: PreferencesRepository? = null,
    private val defaultDebounceMs: Long = 3000L
) {
    constructor(
        syncConfigUseCase: SyncConfigUseCase,
        syncQueueDao: SyncQueueDao,
        localGateway: ConfigSyncLocalGateway,
        applicationScope: CoroutineScope,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        subscriptionsSheetSyncCoordinatorProvider: (() -> SubscriptionsSheetSyncCoordinator)? = null,
        tripsSheetSyncCoordinatorProvider: (() -> TripsSheetSyncCoordinator)? = null,
        preferencesRepository: PreferencesRepository? = null,
        defaultDebounceMs: Long = 3000L
    ) : this(
        syncConfigUseCase = syncConfigUseCase,
        syncQueueDao = syncQueueDao,
        syncQueueDaoProvider = null,
        localGateway = localGateway,
        applicationScope = applicationScope,
        ioDispatcher = ioDispatcher,
        subscriptionsSheetSyncCoordinatorProvider = subscriptionsSheetSyncCoordinatorProvider,
        tripsSheetSyncCoordinatorProvider = tripsSheetSyncCoordinatorProvider,
        preferencesRepository = preferencesRepository,
        defaultDebounceMs = defaultDebounceMs
    )

    private suspend fun resolveSyncQueueDao(): SyncQueueDao =
        syncQueueDao ?: syncQueueDaoProvider?.invoke()
            ?: throw IllegalStateException("SyncQueueDao or provider must be supplied")

    private val pushMutex = Mutex()
    private var pendingPushJob: Job? = null
    var onTriggerQueueSync: (() -> Unit)? = null

    private val enqueueMutex = Mutex()

    /**
     * Saves one OP_CONFIG_PUSH in the queue at once, so a change is not lost if the app closes, then starts queue
     * processing after [debounceMs]. A later call within that time restarts only the wait.
     */
    fun schedulePush(debounceMs: Long = defaultDebounceMs) {
        // Not part of the cancellable wait below
        val saved = applicationScope.launch(ioDispatcher) { enqueueDurablePush() }
        synchronized(this) {
            pendingPushJob?.cancel()
            pendingPushJob = applicationScope.launch(ioDispatcher) {
                try {
                    if (debounceMs > 0) delay(debounceMs)
                    saved.join()
                    onTriggerQueueSync?.invoke()
                } catch (e: CancellationException) {
                    throw e
                }
            }
        }
    }

    /**
     * Leaves exactly one waiting OP_CONFIG_PUSH, newly made. An update already being sent is replaced too: it may
     * have read the data before this change, and finishing it removes only its own entry.
     */
    suspend fun enqueueDurablePush(): Result<Unit> = withContext(ioDispatcher) {
        safeCall {
            enqueueMutex.withLock {
                val dao = resolveSyncQueueDao()
                dao.getAllPending()
                    .filter { it.operationType == SyncQueueEntity.OP_CONFIG_PUSH }
                    .forEach { dao.deleteById(it.id) }
                dao.insert(
                    SyncQueueEntity(
                        transactionId = "config_push_${System.currentTimeMillis()}",
                        operationType = SyncQueueEntity.OP_CONFIG_PUSH,
                        payloadJson = "{}",
                        retryCount = 0,
                        createdAt = System.currentTimeMillis(),
                        status = SyncQueueEntity.STATUS_PENDING
                    )
                )
                Unit
            }
        }
    }

    /**
     * Checks if any local rows are dirty on app startup; if so, enqueues an OP_CONFIG_PUSH
     * and triggers queue processing.
     */
    suspend fun checkAndEnqueueDirtyPushOnStartup(): Result<Unit> = withContext(ioDispatcher) {
        safeCall {
            val dirtySnapshot = localGateway.getDirtySnapshot()
            if (!dirtySnapshot.isEmpty) {
                enqueueDurablePush()
                onTriggerQueueSync?.invoke()
            }
        }
    }

    /**
     * Executes an immediate, serialized push to the remote Config tab.
     */
    suspend fun pushNow(): Result<Unit> = withContext(ioDispatcher) {
        safeCall {
            pushMutex.withLock {
                val res = syncConfigUseCase.push()
                val spreadsheetId = preferencesRepository?.getSpreadsheetIdSync()
                var mirrorError: Throwable? = null
                if (!spreadsheetId.isNullOrBlank()) {
                    try {
                        val subRes = subscriptionsSheetSyncCoordinatorProvider?.invoke()?.mirrorToSheet(spreadsheetId)
                        if (subRes is Result.Error) {
                            Diagnostics.record("ConfigSyncCoordinator", "SUBSCRIPTIONS_MIRROR_FAILED: ${subRes.exception.javaClass.simpleName}")
                            mirrorError = mirrorError ?: subRes.exception
                        }
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        Diagnostics.record("ConfigSyncCoordinator", "SUBSCRIPTIONS_MIRROR_FAILED: ${e.javaClass.simpleName}")
                        mirrorError = mirrorError ?: e
                    }
                    try {
                        val tripRes = tripsSheetSyncCoordinatorProvider?.invoke()?.mirrorToSheet(spreadsheetId)
                        if (tripRes is Result.Error) {
                            Diagnostics.record("ConfigSyncCoordinator", "TRIPS_MIRROR_FAILED: ${tripRes.exception.javaClass.simpleName}")
                            mirrorError = mirrorError ?: tripRes.exception
                        }
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        Diagnostics.record("ConfigSyncCoordinator", "TRIPS_MIRROR_FAILED: ${e.javaClass.simpleName}")
                        mirrorError = mirrorError ?: e
                    }
                }
                if (res is Result.Error) {
                    com.financeautomation.core.utils.CrashlyticsManager.recordNonFatal(
                        throwable = res.exception,
                        locationTag = "ConfigSyncCoordinator.pushNow"
                    )
                    throw res.exception
                }
                // The config push itself worked; report a failed tab mirror so the queued push is tried again
                if (mirrorError != null) throw mirrorError
                Unit
            }
        }
    }

    /**
     * Triggers a pull on application start or foreground, throttled to at most once every 10 minutes.
     */
    suspend fun pullOnForeground(force: Boolean = false): Result<Unit> = withContext(ioDispatcher) {
        safeCall {
            if (force || syncConfigUseCase.shouldPull()) {
                val res = syncConfigUseCase.pull()
                val spreadsheetId = preferencesRepository?.getSpreadsheetIdSync()
                var tabSyncError: Throwable? = null
                if (!spreadsheetId.isNullOrBlank()) {
                    try {
                        val subRes = subscriptionsSheetSyncCoordinatorProvider?.invoke()?.syncSubscriptionsTab(spreadsheetId)
                        if (subRes is Result.Error) {
                            Diagnostics.record("ConfigSyncCoordinator", "SUBSCRIPTIONS_SYNC_FAILED: ${subRes.exception.javaClass.simpleName}")
                            tabSyncError = tabSyncError ?: subRes.exception
                        }
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        Diagnostics.record("ConfigSyncCoordinator", "SUBSCRIPTIONS_SYNC_FAILED: ${e.javaClass.simpleName}")
                        tabSyncError = tabSyncError ?: e
                    }
                    try {
                        val tripRes = tripsSheetSyncCoordinatorProvider?.invoke()?.syncTripsTab(spreadsheetId)
                        if (tripRes is Result.Error) {
                            Diagnostics.record("ConfigSyncCoordinator", "TRIPS_SYNC_FAILED: ${tripRes.exception.javaClass.simpleName}")
                            tabSyncError = tabSyncError ?: tripRes.exception
                        }
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        Diagnostics.record("ConfigSyncCoordinator", "TRIPS_SYNC_FAILED: ${e.javaClass.simpleName}")
                        tabSyncError = tabSyncError ?: e
                    }
                }
                if (res is Result.Error) {
                    com.financeautomation.core.utils.CrashlyticsManager.recordNonFatal(
                        throwable = res.exception,
                        locationTag = "ConfigSyncCoordinator.pullOnForeground"
                    )
                    throw res.exception
                }
                if (tabSyncError != null) throw tabSyncError
            }
        }
    }
}
