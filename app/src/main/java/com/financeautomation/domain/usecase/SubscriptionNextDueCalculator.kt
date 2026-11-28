package com.financeautomation.domain.usecase

import com.financeautomation.domain.model.Subscription

/**
 * Calculates the next due epoch day for a subscription.
 *
 * One shared rule between the Android app and Google Sheets (Column P):
 * - If paused (!sub.active) or deleted (sub.deleted): returns null (empty on sheet).
 * - If active:
 *   1. Oldest unpaid, not dismissed due date (open cycles before today): min of open cycles < today.
 *   2. Else, soonest upcoming open cycle (open cycles on or after today): min of open cycles >= today.
 *   3. Else (e.g. no open cycle row created yet or all past/current cycles closed): next scheduled date
 *      from scheduleUseCase, skipping any dates that are already paid or dismissed.
 */
object SubscriptionNextDueCalculator {

    fun calculateNextDueEpochDay(
        sub: Subscription,
        openCycleEpochDays: List<Long>,
        todayEpochDay: Long,
        scheduleUseCase: SubscriptionScheduleUseCase = SubscriptionScheduleUseCase(),
        resolvedCycleEpochDays: Set<Long> = emptySet()
    ): Long? {
        if (!sub.active || sub.deleted) return null
        val overdue = openCycleEpochDays.filter { it < todayEpochDay }.minOrNull()
        if (overdue != null) return overdue
        val upcoming = openCycleEpochDays.filter { it >= todayEpochDay }.minOrNull()
        if (upcoming != null) return upcoming

        // With no open cycle, advance forward skipping paid, dismissed or skipped dates
        var searchFrom = todayEpochDay
        for (i in 0 until 24) {
            val next = scheduleUseCase.nextDue(sub, searchFrom) ?: break
            if (next !in resolvedCycleEpochDays) {
                return next
            }
            searchFrom = next + 1
        }
        return null
    }
}
