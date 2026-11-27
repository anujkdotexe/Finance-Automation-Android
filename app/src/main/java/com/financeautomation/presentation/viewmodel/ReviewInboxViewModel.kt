package com.financeautomation.presentation.viewmodel

import com.financeautomation.R
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.financeautomation.core.constants.CategoryConstants
import com.financeautomation.core.model.Result
import com.financeautomation.core.model.ReviewState
import com.financeautomation.core.model.SyncState
import com.financeautomation.core.model.TransactionStatus
import com.financeautomation.core.utils.Diagnostics
import com.financeautomation.core.utils.PrivacyScrubber
import com.financeautomation.core.utils.SyncErrorKind
import com.financeautomation.data.local.dao.PendingCaptureDao
import com.financeautomation.data.local.dao.SyncQueueDao
import com.financeautomation.data.local.entity.PendingCaptureEntity
import com.financeautomation.data.local.entity.SyncQueueEntity
import com.financeautomation.domain.model.Account
import com.financeautomation.domain.model.Transaction
import com.financeautomation.domain.model.SubscriptionCycleWithSubscription
import com.financeautomation.domain.repository.AccountRepository
import com.financeautomation.domain.repository.PreferencesRepository
import com.financeautomation.domain.repository.SubscriptionRepository
import com.financeautomation.domain.usecase.SubscriptionActionUseCase
import com.financeautomation.domain.usecase.SubscriptionYesOutcome
import com.financeautomation.domain.repository.TransactionRepository
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.UUID

/**
 * UI state for the Review Inbox screen displaying transactions pending user review.
 */
data class ReviewInboxUiState(
    val items: List<Transaction> = emptyList(),
    val captures: List<PendingCaptureEntity> = emptyList(),
    val newAccountCaptures: List<PendingCaptureEntity> = emptyList(),
    val failedQueueItems: List<SyncQueueEntity> = emptyList(),
    val failedQueueDetails: Map<Long, String> = emptyMap(),
    val isHintDismissed: Boolean = false,
    val isLoading: Boolean = false,
    val selectedTransaction: Transaction? = null,
    val openQuickLogCaptureId: String? = null,
    val lastSyncTimestamp: Long? = null,
    val userMessage: UiText? = null,
    val errorMessage: UiText? = null
) {
    val totalCount: Int
        get() = items.size + captures.size + newAccountCaptures.size + failedQueueItems.size
}

/**
 * ViewModel managing transactions needing review, 1-tap confirmation,
 * duplicate review flags, failed queue recovery, and non-destructive void operations.
 */
class ReviewInboxViewModel(
    private val transactionRepository: TransactionRepository,
    private val directSyncQueueDao: SyncQueueDao? = null,
    private val syncQueueDaoProvider: (suspend () -> SyncQueueDao)? = null,
    private val directPendingCaptureDao: PendingCaptureDao? = null,
    private val pendingCaptureDaoProvider: (suspend () -> PendingCaptureDao)? = null,
    private val accountRepository: AccountRepository? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val subscriptionRepository: SubscriptionRepository? = null,
    private val subscriptionActions: SubscriptionActionUseCase? = null,
    private val preferencesRepository: PreferencesRepository? = null
) : ViewModel() {

    constructor(
        transactionRepository: TransactionRepository,
        syncQueueDao: SyncQueueDao?,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO
    ) : this(
        transactionRepository = transactionRepository,
        directSyncQueueDao = syncQueueDao,
        syncQueueDaoProvider = null,
        directPendingCaptureDao = null,
        pendingCaptureDaoProvider = null,
        accountRepository = null,
        ioDispatcher = ioDispatcher
    )

    constructor(
        transactionRepository: TransactionRepository,
        syncQueueDaoProvider: suspend () -> SyncQueueDao,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO
    ) : this(
        transactionRepository = transactionRepository,
        directSyncQueueDao = null,
        syncQueueDaoProvider = syncQueueDaoProvider,
        directPendingCaptureDao = null,
        pendingCaptureDaoProvider = null,
        accountRepository = null,
        ioDispatcher = ioDispatcher
    )

    constructor(
        transactionRepository: TransactionRepository,
        syncQueueDao: SyncQueueDao?,
        pendingCaptureDao: PendingCaptureDao?,
        accountRepository: AccountRepository?,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO
    ) : this(
        transactionRepository = transactionRepository,
        directSyncQueueDao = syncQueueDao,
        syncQueueDaoProvider = null,
        directPendingCaptureDao = pendingCaptureDao,
        pendingCaptureDaoProvider = null,
        accountRepository = accountRepository,
        ioDispatcher = ioDispatcher
    )

    private val _uiState = MutableStateFlow(ReviewInboxUiState(isLoading = true))
    val uiState: StateFlow<ReviewInboxUiState> = _uiState.asStateFlow()

    private val _subscriptionsDue = MutableStateFlow<List<SubscriptionCycleWithSubscription>>(emptyList())

    /** Subscription cycles that were not answered after three reminders (NEEDS_REVIEW), with their subscription. */
    val subscriptionsDue: StateFlow<List<SubscriptionCycleWithSubscription>> = _subscriptionsDue.asStateFlow()

    init {
        observeNeedsReview()
        observeFailedQueue()
        observeCaptures()
        observeSubscriptionsDue()
        loadHintDismissed()
        observeLastSyncTimestamp()
    }

    private fun observeLastSyncTimestamp() {
        val prefs = preferencesRepository ?: return
        viewModelScope.launch(ioDispatcher) {
            prefs.getLastSyncTimestamp().collect { timestamp ->
                _uiState.update { it.copy(lastSyncTimestamp = timestamp) }
            }
        }
    }

    private fun loadHintDismissed() {
        viewModelScope.launch(ioDispatcher) {
            val dismissed = preferencesRepository?.isNeedsReviewHintDismissed() ?: false
            _uiState.update { it.copy(isHintDismissed = dismissed) }
        }
    }

    /**
     * Dismisses the first-run onboarding hint and persists the choice.
     */
    fun dismissFirstRunHint() {
        _uiState.update { it.copy(isHintDismissed = true) }
        viewModelScope.launch(ioDispatcher) {
            preferencesRepository?.setNeedsReviewHintDismissed(true)
        }
    }

    private fun observeSubscriptionsDue() {
        val repo = subscriptionRepository ?: return
        viewModelScope.launch(ioDispatcher) {
            repo.observeNeedsReviewCycles()
                .catch { e -> Diagnostics.record("ReviewInboxViewModel", "observeSubscriptionsDue: ${e.javaClass.simpleName}") }
                .collect { _subscriptionsDue.value = it }
        }
    }

    /**
     * Yes: logs the expense and marks the cycle paid. When the amount varies, the prefilled expense
     * sheet is opened through the same path as a capture confirmation.
     */
    fun subscriptionYes(cycleId: String) {
        val actions = subscriptionActions ?: return
        viewModelScope.launch(ioDispatcher) {
            when (val outcome = actions.yes(cycleId)) {
                is SubscriptionYesOutcome.Logged ->
                    _uiState.update { it.copy(userMessage = UiText.res(R.string.review_msg_subscription_saved)) }
                is SubscriptionYesOutcome.NeedsAmount ->
                    _uiState.update { it.copy(openQuickLogCaptureId = outcome.captureId) }
                is SubscriptionYesOutcome.Failed -> {
                    Diagnostics.record("ReviewInboxViewModel", "subscription_failed: ${outcome.message}")
                    _uiState.update { it.copy(errorMessage = UiText.res(R.string.err_save_failed_generic)) }
                }
                SubscriptionYesOutcome.PastMonth ->
                    _uiState.update {
                        it.copy(errorMessage = UiText.res(R.string.review_err_previous_month))
                    }
                SubscriptionYesOutcome.NotFound, SubscriptionYesOutcome.AlreadyResolved -> Unit
            }
        }
    }

    /** Not yet: the cycle goes back to DUE with its reminder count reset to 2. */
    fun subscriptionNotYet(cycleId: String) {
        val actions = subscriptionActions ?: return
        viewModelScope.launch(ioDispatcher) { actions.notYet(cycleId) }
    }

    /** Skip this time: the cycle is marked SKIPPED and no expense is logged. */
    fun subscriptionSkip(cycleId: String) {
        val actions = subscriptionActions ?: return
        viewModelScope.launch(ioDispatcher) { actions.skip(cycleId) }
    }

    private suspend fun resolveSyncQueueDao(): SyncQueueDao? =
        directSyncQueueDao ?: syncQueueDaoProvider?.invoke()

    private suspend fun resolvePendingCaptureDao(): PendingCaptureDao? =
        directPendingCaptureDao ?: pendingCaptureDaoProvider?.invoke()

    private fun observeFailedQueue() {
        viewModelScope.launch(ioDispatcher) {
            val qDao = resolveSyncQueueDao() ?: return@launch
            qDao.getFailedQueueFlow()
                .catch { e -> Diagnostics.record("ReviewInboxViewModel", "observeFailedQueue: ${e.javaClass.simpleName}") }
                .collect { failedItems ->
                    val detailsMap = mutableMapOf<Long, String>()
                    for (item in failedItems) {
                        try {
                            when (item.operationType) {
                                SyncQueueEntity.OP_INSERT,
                                SyncQueueEntity.OP_UPDATE,
                                SyncQueueEntity.OP_VOID -> {
                                    val txn = transactionRepository.getTransactionById(item.transactionId)
                                    if (txn != null) {
                                        val formatted = String.format(java.util.Locale.US, "%.2f", txn.totalAmount)
                                        val merchantName = txn.merchant.ifBlank { "Expense" }
                                        val cat = if (txn.category.isNotBlank()) " • ${txn.category}" else ""
                                        detailsMap[item.id] = "$merchantName • ₹$formatted$cat"
                                    }
                                }
                                SyncQueueEntity.OP_LOG_CREDIT -> {
                                    val req = com.financeautomation.data.remote.AccountingRequestJsonAdapter.creditRequestFromJson(item.payloadJson)
                                    val formatted = String.format(java.util.Locale.US, "%.2f", req.amount)
                                    val settler = if (req.settler.isNotBlank()) " • ${req.settler}" else ""
                                    detailsMap[item.id] = "${req.inflowType} • ₹$formatted$settler"
                                }
                                SyncQueueEntity.OP_LOG_PAYABLE -> {
                                    val req = com.financeautomation.data.remote.AccountingRequestJsonAdapter.payableRequestFromJson(item.payloadJson)
                                    val formatted = String.format(java.util.Locale.US, "%.2f", req.amount)
                                    val creditor = if (req.creditor.isNotBlank()) " • ${req.creditor}" else ""
                                    detailsMap[item.id] = "Payable • ₹$formatted$creditor"
                                }
                                SyncQueueEntity.OP_LOG_REPAYMENT -> {
                                    val req = com.financeautomation.data.remote.AccountingRequestJsonAdapter.repaymentRequestFromJson(item.payloadJson)
                                    val formatted = String.format(java.util.Locale.US, "%.2f", req.amount)
                                    val person = if (req.creditor.isNotBlank()) " • ${req.creditor}" else ""
                                    detailsMap[item.id] = "Repayment • ₹$formatted$person"
                                }
                            }
                        } catch (e: Exception) {
                            if (e is kotlinx.coroutines.CancellationException) throw e
                        }
                    }
                    _uiState.update { it.copy(failedQueueItems = failedItems, failedQueueDetails = detailsMap) }
                }
        }
    }

    private fun observeCaptures() {
        viewModelScope.launch(ioDispatcher) {
            val captureDao = resolvePendingCaptureDao() ?: return@launch
            combine(
                captureDao.getNeedsReviewCapturesFlow(),
                captureDao.getNewAccountCapturesFlow()
            ) { needsReview, newAccounts ->
                Pair(needsReview, newAccounts)
            }.catch { e -> Diagnostics.record("ReviewInboxViewModel", "observeCaptures: ${e.javaClass.simpleName}") }
                .collect { (needsReview, newAccounts) ->
                    val newAccountIds = newAccounts.map { it.id }.toSet()
                    val regularCaptures = needsReview.filter { it.id !in newAccountIds }
                    _uiState.update {
                        it.copy(
                            captures = regularCaptures,
                            newAccountCaptures = newAccounts
                        )
                    }
                }
        }
    }

    fun confirmCapture(id: String) {
        _uiState.update { it.copy(openQuickLogCaptureId = id) }
    }

    fun clearOpenQuickLogCaptureId() {
        _uiState.update { it.copy(openQuickLogCaptureId = null) }
    }

    fun dismissCapture(id: String) {
        viewModelScope.launch(ioDispatcher) {
            val captureDao = resolvePendingCaptureDao() ?: return@launch
            captureDao.updateState(id, PendingCaptureEntity.STATE_DISMISSED)
            _uiState.update { it.copy(userMessage = UiText.res(R.string.review_msg_capture_dismissed)) }
        }
    }

    fun addAccountFromCapture(captureId: String, name: String, lastFour: String) {
        viewModelScope.launch(ioDispatcher) {
            val accountRepo = accountRepository ?: return@launch
            val captureDao = resolvePendingCaptureDao() ?: return@launch

            val trimmedName = name.trim()
            val trimmedLastFour = lastFour.trim()
            val existingAccounts = accountRepo.getAllAccounts(includeArchived = true)

            val validationError: UiText? = when {
                trimmedName.isBlank() -> UiText.res(R.string.settings_err_account_blank)
                existingAccounts.any { it.name.equals(trimmedName, ignoreCase = true) } ||
                    trimmedName.equals(CategoryConstants.ACCOUNT_CASH, ignoreCase = true) ||
                    trimmedName.equals(CategoryConstants.ACCOUNT_OTHER, ignoreCase = true) ->
                    UiText.res(R.string.settings_err_account_exists, trimmedName)
                trimmedLastFour.isNotEmpty() && !(trimmedLastFour.length == 4 && trimmedLastFour.all { it in '0'..'9' }) ->
                    UiText.res(R.string.review_err_last_four_digits)
                else -> null
            }
            if (validationError != null) {
                _uiState.update { it.copy(errorMessage = validationError) }
                return@launch
            }

            val isFirst = existingAccounts.isEmpty()
            val newAccount = Account(
                id = UUID.randomUUID().toString(),
                name = trimmedName,
                lastFourDigits = trimmedLastFour.ifBlank { null },
                isDefault = isFirst
            )
            accountRepo.insertAccount(newAccount)
            if (isFirst) {
                accountRepo.setDefaultAccount(newAccount.id)
            }

            val capture = captureDao.getById(captureId)
            if (capture != null) {
                val updatedFlags = capture.flags
                    .split(",")
                    .map { it.trim() }
                    .filter { it.isNotBlank() && !it.equals(PendingCaptureEntity.FLAG_NEW_ACCOUNT, ignoreCase = true) }
                    .joinToString(",")
                val updated = capture.copy(
                    inferredAccount = newAccount.name,
                    flags = updatedFlags,
                    detectedAccountHint = null,
                    updatedAt = System.currentTimeMillis()
                )
                captureDao.update(updated)
            }
            _uiState.update { it.copy(userMessage = UiText.res(R.string.review_msg_account_added)) }
        }
    }

    suspend fun confirmAllEligible(): Int {
        val currentItems = transactionRepository.getNeedsReview().firstOrNull() ?: _uiState.value.items
        var confirmedCount = 0
        val failedTransactionIds: Set<String> = resolveSyncQueueDao()
            ?.getFailedQueueFlow()?.firstOrNull()
            ?.map { it.transactionId }?.toSet()
            ?: _uiState.value.failedQueueItems.map { it.transactionId }.toSet()

        for (txn in currentItems) {
            val isEligible = txn.reviewState == ReviewState.NEEDS_REVIEW &&
                txn.totalAmount > 0.0 &&
                txn.category.isNotBlank() &&
                !txn.isPossibleDuplicate &&
                txn.status != TransactionStatus.VOID &&
                txn.account.isNotBlank() &&
                txn.id !in failedTransactionIds

            if (isEligible) {
                val updated = txn.copy(
                    reviewState = ReviewState.CONFIRMED,
                    syncState = SyncState.PENDING,
                    isPossibleDuplicate = false
                )
                val res = transactionRepository.updateTransaction(updated)
                if (res is Result.Success) {
                    confirmedCount++
                }
            }
        }
        if (confirmedCount > 0) {
            _uiState.update { it.copy(userMessage = UiText.res(R.string.review_msg_confirmed_transactions, confirmedCount)) }
        }
        return confirmedCount
    }

    fun confirmAll() {
        viewModelScope.launch(ioDispatcher) {
            confirmAllEligible()
        }
    }

    fun keepBoth(id: String) {
        viewModelScope.launch(ioDispatcher) {
            val target = transactionRepository.getTransactionById(id) ?: return@launch
            val otherId = target.duplicateOfId ?: transactionRepository.getTransactions().firstOrNull()?.find { it.duplicateOfId == id }?.id
            val other = otherId?.let { transactionRepository.getTransactionById(it) }

            val updatedTarget = target.copy(
                isPossibleDuplicate = false,
                duplicateOfId = null,
                reviewState = ReviewState.CONFIRMED,
                syncState = SyncState.PENDING
            )
            transactionRepository.updateTransaction(updatedTarget)

            if (other != null) {
                val updatedOther = other.copy(
                    isPossibleDuplicate = false,
                    duplicateOfId = null,
                    reviewState = ReviewState.CONFIRMED,
                    syncState = SyncState.PENDING
                )
                transactionRepository.updateTransaction(updatedOther)
            }
            _uiState.update { it.copy(userMessage = UiText.res(R.string.review_msg_kept_both)) }
        }
    }

    fun keepOne(id: String) {
        viewModelScope.launch(ioDispatcher) {
            val target = transactionRepository.getTransactionById(id) ?: return@launch
            val otherId = target.duplicateOfId ?: transactionRepository.getTransactions().firstOrNull()?.find { it.duplicateOfId == id }?.id
            val other = otherId?.let { transactionRepository.getTransactionById(it) }

            if (other == null) {
                val voided = transactionRepository.voidTransaction(target.id)
                if (voided is Result.Error) {
                    showVoidFailure(voided)
                    return@launch
                }
            } else {
                val (newer, older) = if (target.timestamp >= other.timestamp) Pair(target, other) else Pair(other, target)
                val voided = transactionRepository.voidTransaction(newer.id)
                if (voided is Result.Error) {
                    showVoidFailure(voided)
                    return@launch
                }
                val updatedOlder = older.copy(
                    isPossibleDuplicate = false,
                    duplicateOfId = null,
                    reviewState = ReviewState.CONFIRMED,
                    syncState = SyncState.PENDING
                )
                transactionRepository.updateTransaction(updatedOlder)
            }
            _uiState.update { it.copy(userMessage = UiText.res(R.string.review_msg_kept_one)) }
        }
    }

    fun retryQueueItem(id: Long) {
        viewModelScope.launch(ioDispatcher) {
            val qDao = resolveSyncQueueDao() ?: return@launch
            qDao.resetQueueItem(id)
            transactionRepository.syncPendingTransactions(userInitiated = true)
            _uiState.update { it.copy(userMessage = UiText.res(R.string.review_msg_queued_for_retry)) }
        }
    }

    fun discardQueueItem(id: Long) {
        viewModelScope.launch(ioDispatcher) {
            // A failed void never reached the sheet, which still shows the entry: say that it will come back
            val wasVoid = resolveSyncQueueDao()?.getById(id)?.operationType == SyncQueueEntity.OP_VOID
            when (transactionRepository.discardQueueItem(id)) {
                is Result.Error -> _uiState.update { it.copy(errorMessage = UiText.res(R.string.review_err_discard_failed)) }
                else -> _uiState.update {
                    it.copy(userMessage = UiText.res(if (wasVoid) R.string.review_msg_void_discarded_returns else R.string.review_msg_operation_discarded))
                }
            }
        }
    }

    private fun observeNeedsReview() {
        viewModelScope.launch(ioDispatcher) {
            transactionRepository.getNeedsReview()
                .catch { exception ->
                    Diagnostics.record("ReviewInboxViewModel", "observeNeedsReview: ${exception.javaClass.simpleName}")
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            errorMessage = UiText.res(R.string.review_err_load_failed)
                        )
                    }
                }
                .collect { items ->
                    _uiState.update {
                        it.copy(
                            items = items,
                            isLoading = false
                        )
                    }
                }
        }
    }

    /**
     * 1-tap confirms a transaction, optionally updating its category.
     */
    fun confirmTransaction(txnId: String, category: String? = null) {
        viewModelScope.launch(ioDispatcher) {
            val existing = transactionRepository.getTransactionById(txnId)
            if (existing == null) {
                _uiState.update { it.copy(errorMessage = UiText.res(R.string.review_err_transaction_not_found)) }
                return@launch
            }

            val resolvedCategory = if (!category.isNullOrBlank()) {
                val trimmed = category.trim()
                if (trimmed.equals("saving", ignoreCase = true) || trimmed.equals("savings", ignoreCase = true)) {
                    CategoryConstants.CATEGORY_SAVINGS
                } else {
                    try {
                        CategoryConstants.normalizeCategory(trimmed)
                    } catch (e: Exception) {
                        Diagnostics.record("ReviewInboxViewModel", "${e.javaClass.simpleName}: normalizeCategory fallback")
                        trimmed
                    }
                }
            } else {
                existing.category
            }

            val updated = existing.copy(
                category = resolvedCategory,
                reviewState = ReviewState.CONFIRMED,
                syncState = SyncState.PENDING,
                isPossibleDuplicate = false
            )

            when (val result = transactionRepository.updateTransaction(updated)) {
                is Result.Success -> {
                    _uiState.update {
                        it.copy(userMessage = UiText.res(R.string.review_msg_transaction_confirmed))
                    }
                }
                is Result.Error -> {
                    Diagnostics.record("ReviewInboxViewModel", "confirm_failed: ${SyncErrorKind.safeCode("review confirm", result.throwable)} ${PrivacyScrubber.scrub(result.message.orEmpty())}")
                    _uiState.update {
                        it.copy(
                            errorMessage = EditBlockText.of(result.throwable)
                                ?: UiText.dynamic(SyncErrorKind.formatUserMessage("review confirm", result.throwable))
                        )
                    }
                }
                is Result.Loading -> {}
            }
        }
    }

    /**
     * Non-destructively voids a transaction from review inbox.
     */
    fun voidTransaction(txnId: String) {
        viewModelScope.launch(ioDispatcher) {
            when (val result = transactionRepository.voidTransaction(txnId)) {
                is Result.Success -> {
                    _uiState.update {
                        it.copy(userMessage = UiText.res(R.string.review_msg_transaction_voided))
                    }
                }
                is Result.Error -> showVoidFailure(result)
                is Result.Loading -> {}
            }
        }
    }

    /** A refused void says why; any other failure keeps the general message. */
    private fun showVoidFailure(result: Result.Error) {
        Diagnostics.record("ReviewInboxViewModel", "void_failed: ${SyncErrorKind.safeCode("review void", result.throwable)} ${PrivacyScrubber.scrub(result.message.orEmpty())}")
        val blocked = result.throwable as? com.financeautomation.domain.model.VoidBlockedException
        val message = if (blocked != null) {
            val src = blocked.sourceMonth
            if (src != null && blocked.reason == com.financeautomation.domain.model.VoidDecision.BlockReason.CARRIED_COPY) {
                UiText.res(R.string.void_blocked_carried_copy, src)
            } else {
                UiText.res(com.financeautomation.presentation.components.VoidDialogUtils.blockMessageResId(blocked.reason))
            }
        } else {
            UiText.dynamic(SyncErrorKind.formatUserMessage("review void", result.throwable))
        }
        _uiState.update { it.copy(errorMessage = message) }
    }

    /**
     * Selects a transaction to open details / split bottom sheet.
     */
    fun selectTransaction(transaction: Transaction) {
        _uiState.update { it.copy(selectedTransaction = transaction) }
    }

    /**
     * Clears selected transaction.
     */
    fun clearSelection() {
        _uiState.update { it.copy(selectedTransaction = null) }
    }

    /**
     * Clears user and error messages.
     */
    fun clearMessages() {
        _uiState.update { it.copy(userMessage = null, errorMessage = null) }
    }

    companion object {
        fun provideFactory(
            transactionRepository: TransactionRepository,
            syncQueueDaoProvider: (suspend () -> SyncQueueDao)? = null,
            pendingCaptureDaoProvider: (suspend () -> PendingCaptureDao)? = null,
            accountRepository: AccountRepository? = null,
            ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
            subscriptionRepository: SubscriptionRepository? = null,
            subscriptionActions: SubscriptionActionUseCase? = null,
            preferencesRepository: PreferencesRepository? = null
        ): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return ReviewInboxViewModel(
                    transactionRepository = transactionRepository,
                    syncQueueDaoProvider = syncQueueDaoProvider,
                    pendingCaptureDaoProvider = pendingCaptureDaoProvider,
                    accountRepository = accountRepository,
                    ioDispatcher = ioDispatcher,
                    subscriptionRepository = subscriptionRepository,
                    subscriptionActions = subscriptionActions,
                    preferencesRepository = preferencesRepository
                ) as T
            }
        }
    }
}
