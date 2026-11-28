package com.financeautomation.presentation.viewmodel

import com.financeautomation.domain.model.Subscription
import com.financeautomation.domain.model.SubscriptionCycleState
import com.financeautomation.domain.model.SubscriptionFrequency
import com.financeautomation.domain.usecase.FakeSubscriptionRepository
import com.financeautomation.domain.usecase.SubscriptionScheduleUseCase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SubscriptionsViewModelTest {

    private val dispatcher = StandardTestDispatcher()
    private lateinit var repo: FakeSubscriptionRepository
    private lateinit var viewModel: SubscriptionsViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        repo = FakeSubscriptionRepository()
        viewModel = SubscriptionsViewModel(repo)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun initialState_emptySubscriptions() = runTest {
        advanceUntilIdle()
        val state = viewModel.uiState.value
        assertFalse(state.isLoading)
        assertTrue(state.subscriptions.isEmpty())
        assertTrue(state.activeSubscriptions.isEmpty())
        assertEquals(0.0, state.totalMonthlySpend, 0.001)
    }

    @Test
    fun observeSubscriptions_computesTotalMonthlySpendAccurately() = runTest {
        advanceUntilIdle()

        repo.addSubscription(
            Subscription(
                id = "sub_1",
                name = "Netflix",
                amount = 649.0,
                frequency = SubscriptionFrequency.MONTHLY,
                anchorEpochDay = 20000,
                account = "HDFC",
                active = true
            )
        )
        repo.addSubscription(
            Subscription(
                id = "sub_2",
                name = "Spotify",
                amount = 119.0,
                frequency = SubscriptionFrequency.MONTHLY,
                anchorEpochDay = 20000,
                account = "ICICI",
                active = true
            )
        )
        repo.addSubscription(
            Subscription(
                id = "sub_3",
                name = "Gym",
                amount = 12000.0,
                frequency = SubscriptionFrequency.YEARLY,
                anchorEpochDay = 20000,
                account = "HDFC",
                active = true
            )
        )
        repo.addSubscription(
            Subscription(
                id = "sub_4",
                name = "Old Magazine",
                amount = 500.0,
                frequency = SubscriptionFrequency.MONTHLY,
                anchorEpochDay = 20000,
                account = "Cash",
                active = false
            )
        )

        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertEquals(4, state.subscriptions.size)
        assertEquals(3, state.activeSubscriptions.size)
        assertEquals(1, state.pausedSubscriptions.size)
        // 649 (Netflix) + 119 (Spotify) + 1000 (Gym yearly / 12) = 1768.0
        assertEquals(1768.0, state.totalMonthlySpend, 0.01)
    }

    @Test
    fun addSubscription_insertsNewActiveSubscription() = runTest {
        advanceUntilIdle()

        viewModel.addSubscription(
            name = "Disney+",
            amount = 299.0,
            frequency = SubscriptionFrequency.MONTHLY,
            account = "HDFC",
            remind = true
        )

        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertEquals(1, state.activeSubscriptions.size)
        val added = state.activeSubscriptions.first()
        assertEquals("Disney+", added.name)
        assertEquals(299.0, added.amount!!, 0.01)
        assertTrue(added.active)
    }

    @Test
    fun toggleSubscriptionActive_pausesAndResumes() = runTest {
        advanceUntilIdle()

        val sub = Subscription(
            id = "sub_toggle",
            name = "Hotstar",
            amount = 149.0,
            frequency = SubscriptionFrequency.MONTHLY,
            anchorEpochDay = 20000,
            account = "HDFC",
            active = true
        )
        repo.addSubscription(sub)
        advanceUntilIdle()

        assertEquals(1, viewModel.uiState.value.activeSubscriptions.size)

        viewModel.toggleSubscriptionActive("sub_toggle", false)
        advanceUntilIdle()

        assertEquals(0, viewModel.uiState.value.activeSubscriptions.size)
        assertEquals(1, viewModel.uiState.value.pausedSubscriptions.size)

        viewModel.toggleSubscriptionActive("sub_toggle", true)
        advanceUntilIdle()

        assertEquals(1, viewModel.uiState.value.activeSubscriptions.size)
        assertEquals(0, viewModel.uiState.value.pausedSubscriptions.size)
    }

    @Test
    fun pauseAndResumeSubscription_delegatesAccurately() = runTest {
        advanceUntilIdle()

        val sub = Subscription(
            id = "sub_p_r",
            name = "Prime Video",
            amount = 1499.0,
            frequency = SubscriptionFrequency.YEARLY,
            anchorEpochDay = 20000,
            account = "ICICI",
            active = true
        )
        repo.addSubscription(sub)
        advanceUntilIdle()

        viewModel.pauseSubscription("sub_p_r")
        advanceUntilIdle()
        assertFalse(repo.getSubscription("sub_p_r")!!.active)
        assertEquals(1, viewModel.uiState.value.pausedSubscriptions.size)

        viewModel.resumeSubscription("sub_p_r")
        advanceUntilIdle()
        assertTrue(repo.getSubscription("sub_p_r")!!.active)
        assertEquals(1, viewModel.uiState.value.activeSubscriptions.size)
    }

    @Test
    fun deleteSubscription_removesSubscriptionPermanently() = runTest {
        advanceUntilIdle()

        val sub = Subscription(
            id = "sub_del",
            name = "Old Gym",
            amount = 1000.0,
            frequency = SubscriptionFrequency.MONTHLY,
            anchorEpochDay = 20000,
            account = "HDFC",
            active = true
        )
        repo.addSubscription(sub)
        advanceUntilIdle()

        assertEquals(1, viewModel.uiState.value.subscriptions.size)

        viewModel.deleteSubscription("sub_del")
        advanceUntilIdle()

        assertEquals(0, viewModel.uiState.value.subscriptions.size)
        assertTrue(repo.getSubscription("sub_del") == null)
    }

    @Test
    fun updateSubscription_updatesDetails() = runTest {
        advanceUntilIdle()

        val sub = Subscription(
            id = "sub_upd",
            name = "Gym Basic",
            amount = 1000.0,
            frequency = SubscriptionFrequency.MONTHLY,
            anchorEpochDay = 20000,
            account = "HDFC",
            active = true
        )
        repo.addSubscription(sub)
        advanceUntilIdle()

        val updated = sub.copy(name = "Gym Premium", amount = 1500.0)
        viewModel.updateSubscription(updated)
        advanceUntilIdle()

        val retrieved = repo.getSubscription("sub_upd")
        assertEquals("Gym Premium", retrieved?.name)
        assertEquals(1500.0, retrieved?.amount ?: 0.0, 0.001)
    }

    @Test
    fun resumeSkipsDueDatesInsidePause() = runTest {
        val may10 = java.time.LocalDate.of(2026, 5, 10).toEpochDay()
        val may20Millis = java.time.LocalDate.of(2026, 5, 20).atStartOfDay(SubscriptionScheduleUseCase.IST).toInstant().toEpochMilli()

        val customVm = SubscriptionsViewModel(
            subscriptionRepository = repo,
            clock = { may20Millis }
        )

        val sub = Subscription(
            id = "sub_netflix_pause",
            name = "Netflix",
            amount = 649.0,
            frequency = SubscriptionFrequency.MONTHLY,
            anchorEpochDay = may10,
            account = "HDFC",
            active = false
        )
        repo.addSubscription(sub)
        advanceUntilIdle()

        customVm.resumeSubscription("sub_netflix_pause")
        advanceUntilIdle()

        assertTrue(repo.getSubscription("sub_netflix_pause")!!.active)

        val cycles = repo.cycles.value.values.filter { it.subscriptionId == "sub_netflix_pause" }
        assertEquals(1, cycles.size)
        val cycle = cycles.first()
        assertEquals(may10, cycle.dueEpochDay)
        assertEquals(SubscriptionCycleState.SKIPPED, cycle.state)
    }

    @Test
    fun nextDue_dueToday_showsUpcomingNotOverdue() = runTest {
        val today = java.time.LocalDate.of(2026, 11, 28).toEpochDay()
        val todayMillis = java.time.LocalDate.of(2026, 11, 28).atStartOfDay(SubscriptionScheduleUseCase.IST).toInstant().toEpochMilli()

        val testVm = SubscriptionsViewModel(subscriptionRepository = repo, clock = { todayMillis })

        val sub = Subscription(
            id = "sub_today",
            name = "Netflix",
            amount = 649.0,
            frequency = SubscriptionFrequency.MONTHLY,
            anchorEpochDay = today,
            account = "HDFC",
            active = true
        )
        repo.addSubscription(sub)
        repo.addCycle("sub_today", today, SubscriptionCycleState.DUE)
        advanceUntilIdle()

        val state = testVm.uiState.value
        assertEquals("Netflix", state.nextDueSubscription?.name)
        assertEquals(today, state.nextDueEpochDay)
        assertFalse("Due today must not be marked overdue", state.nextDueOverdue)
    }

    @Test
    fun nextDue_overdueByOneDay_showsOverdue() = runTest {
        val today = java.time.LocalDate.of(2026, 11, 28).toEpochDay()
        val todayMillis = java.time.LocalDate.of(2026, 11, 28).atStartOfDay(SubscriptionScheduleUseCase.IST).toInstant().toEpochMilli()

        val testVm = SubscriptionsViewModel(subscriptionRepository = repo, clock = { todayMillis })

        val sub = Subscription(
            id = "sub_overdue_1",
            name = "Spotify",
            amount = 119.0,
            frequency = SubscriptionFrequency.MONTHLY,
            anchorEpochDay = today - 1,
            account = "ICICI",
            active = true
        )
        repo.addSubscription(sub)
        repo.addCycle("sub_overdue_1", today - 1, SubscriptionCycleState.DUE)
        advanceUntilIdle()

        val state = testVm.uiState.value
        assertEquals("Spotify", state.nextDueSubscription?.name)
        assertEquals(today - 1, state.nextDueEpochDay)
        assertTrue("Overdue by one day must be clearly marked overdue", state.nextDueOverdue)
    }

    @Test
    fun nextDue_paidAfterDue_notOverdue() = runTest {
        val today = java.time.LocalDate.of(2026, 11, 28).toEpochDay()
        val todayMillis = java.time.LocalDate.of(2026, 11, 28).atStartOfDay(SubscriptionScheduleUseCase.IST).toInstant().toEpochMilli()

        val testVm = SubscriptionsViewModel(subscriptionRepository = repo, clock = { todayMillis })

        val sub = Subscription(
            id = "sub_paid",
            name = "Gym",
            amount = 1500.0,
            frequency = SubscriptionFrequency.MONTHLY,
            anchorEpochDay = today - 1,
            account = "HDFC",
            active = true
        )
        repo.addSubscription(sub)
        // Cycle from yesterday was paid
        repo.addCycle("sub_paid", today - 1, SubscriptionCycleState.PAID, transactionId = "txn_123")
        // Next cycle is upcoming in 29 days
        repo.addCycle("sub_paid", today + 29, SubscriptionCycleState.DUE)
        advanceUntilIdle()

        val state = testVm.uiState.value
        assertEquals("Gym", state.nextDueSubscription?.name)
        assertEquals(today + 29, state.nextDueEpochDay)
        assertFalse("Paid cycle must not be marked overdue", state.nextDueOverdue)
    }

    @Test
    fun nextDue_dismissed_notOverdue() = runTest {
        val today = java.time.LocalDate.of(2026, 11, 28).toEpochDay()
        val todayMillis = java.time.LocalDate.of(2026, 11, 28).atStartOfDay(SubscriptionScheduleUseCase.IST).toInstant().toEpochMilli()

        val testVm = SubscriptionsViewModel(subscriptionRepository = repo, clock = { todayMillis })

        val sub = Subscription(
            id = "sub_dismissed",
            name = "Cloud Storage",
            amount = 130.0,
            frequency = SubscriptionFrequency.MONTHLY,
            anchorEpochDay = today - 1,
            account = "Google",
            active = true
        )
        repo.addSubscription(sub)
        // Cycle from yesterday was dismissed/skipped
        repo.addCycle("sub_dismissed", today - 1, SubscriptionCycleState.SKIPPED)
        // Next cycle is upcoming in 29 days
        repo.addCycle("sub_dismissed", today + 29, SubscriptionCycleState.DUE)
        advanceUntilIdle()

        val state = testVm.uiState.value
        assertEquals("Cloud Storage", state.nextDueSubscription?.name)
        assertEquals(today + 29, state.nextDueEpochDay)
        assertFalse("Dismissed cycle must not be marked overdue", state.nextDueOverdue)
    }

    @Test
    fun nextDue_paused_neverShows() = runTest {
        val today = java.time.LocalDate.of(2026, 11, 28).toEpochDay()
        val todayMillis = java.time.LocalDate.of(2026, 11, 28).atStartOfDay(SubscriptionScheduleUseCase.IST).toInstant().toEpochMilli()

        val testVm = SubscriptionsViewModel(subscriptionRepository = repo, clock = { todayMillis })

        val sub = Subscription(
            id = "sub_paused",
            name = "Paused Sub",
            amount = 500.0,
            frequency = SubscriptionFrequency.MONTHLY,
            anchorEpochDay = today - 1,
            account = "HDFC",
            active = false // Paused!
        )
        repo.addSubscription(sub)
        repo.addCycle("sub_paused", today - 1, SubscriptionCycleState.DUE)
        advanceUntilIdle()

        val state = testVm.uiState.value
        assertNull("Paused subscription must never show in Next Due", state.nextDueSubscription)
        assertFalse(state.nextDueOverdue)
    }

    @Test
    fun nextDue_twoOverdue_showsOldestOverdue() = runTest {
        val today = java.time.LocalDate.of(2026, 11, 28).toEpochDay()
        val todayMillis = java.time.LocalDate.of(2026, 11, 28).atStartOfDay(SubscriptionScheduleUseCase.IST).toInstant().toEpochMilli()

        val testVm = SubscriptionsViewModel(subscriptionRepository = repo, clock = { todayMillis })

        val subA = Subscription(
            id = "sub_a",
            name = "Sub A Older",
            amount = 100.0,
            frequency = SubscriptionFrequency.MONTHLY,
            anchorEpochDay = today - 5,
            account = "HDFC",
            active = true
        )
        val subB = Subscription(
            id = "sub_b",
            name = "Sub B Newer",
            amount = 200.0,
            frequency = SubscriptionFrequency.MONTHLY,
            anchorEpochDay = today - 2,
            account = "HDFC",
            active = true
        )
        repo.addSubscription(subA)
        repo.addSubscription(subB)
        repo.addCycle("sub_a", today - 5, SubscriptionCycleState.DUE)
        repo.addCycle("sub_b", today - 2, SubscriptionCycleState.DUE)
        advanceUntilIdle()

        val state = testVm.uiState.value
        assertEquals("Must pick oldest overdue subscription", "Sub A Older", state.nextDueSubscription?.name)
        assertEquals(today - 5, state.nextDueEpochDay)
        assertTrue("Must be marked overdue", state.nextDueOverdue)
    }

    @Test
    fun nextDue_none_showsNull() = runTest {
        val today = java.time.LocalDate.of(2026, 11, 28).toEpochDay()
        val todayMillis = java.time.LocalDate.of(2026, 11, 28).atStartOfDay(SubscriptionScheduleUseCase.IST).toInstant().toEpochMilli()

        val testVm = SubscriptionsViewModel(subscriptionRepository = repo, clock = { todayMillis })
        advanceUntilIdle()

        val state = testVm.uiState.value
        assertNull("Empty subscriptions must show null next due", state.nextDueSubscription)
        assertFalse(state.nextDueOverdue)
    }
}

