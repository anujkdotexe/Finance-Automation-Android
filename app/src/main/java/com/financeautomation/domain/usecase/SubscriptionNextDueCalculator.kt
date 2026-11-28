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
 *   3. Else (e.g. no open cycle row created yet or all past cycles closed): next scheduled date
 *      from scheduleUseCase.nextDue(sub, todayEpochDay).
 */
object SubscriptionNextDueCalculator {

    fun calculateNextDueEpochDay(
        sub: Subscription,
        openCycleEpochDays: List<Long>,
        todayEpochDay: Long,
        scheduleUseCase: SubscriptionScheduleUseCase = SubscriptionScheduleUseCase()
    ): Long? {
        if (!sub.active || sub.deleted) return null
        val overdue = openCycleEpochDays.filter { it < todayEpochDay }.minOrNull()
        if (overdue != null) return overdue
        val upcoming = openCycleEpochDays.filter { it >= todayEpochDay }.minOrNull()
        if (upcoming != null) return upcoming
        return scheduleUseCase.nextDue(sub, todayEpochDay)
    }
}
