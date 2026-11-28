package com.financeautomation.data.remote

import com.financeautomation.core.constants.SheetSchemaConstants
import com.financeautomation.core.utils.DateSerialUtils
import com.financeautomation.domain.model.Subscription
import com.financeautomation.domain.model.SubscriptionCycleState
import com.financeautomation.domain.model.SubscriptionFrequency
import com.financeautomation.domain.usecase.SubscriptionNextDueCalculator
import com.financeautomation.domain.usecase.SubscriptionScheduleUseCase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

/**
 * Tests Subscriptions Next Due calculations, Google Sheets Column P writing,
 * and Dashboard formula parity across all required scenarios:
 * 1. Began three months ago and paid every cycle (shows next upcoming, not overdue)
 * 2. One missed cycle (shows oldest unpaid cycle, marked Overdue)
 * 3. Dismissed cycle (shows next upcoming, not overdue)
 * 4. Paused subscription (empty value written, never shows)
 * 5. Two overdue cycles (shows the oldest overdue cycle)
 * 6. None (shows 'None upcoming')
 * 7. Due today (shows upcoming, not overdue)
 * 8. Upgrade of an old workbook (adds Column P, formats DATE, hides cols 14..16)
 */
class SubscriptionsNextDueParityTest {

    private val scheduleUseCase = SubscriptionScheduleUseCase()
    private val fixedToday = LocalDate.of(2026, 11, 20)
    private val todayEpochDay = fixedToday.toEpochDay()

    private fun evaluateFormulaOnSheetRows(
        rows: List<List<Any?>>,
        todayDate: LocalDate = fixedToday
    ): String {
        // Simulates Google Sheets formula:
        // =IFERROR(IF(INDEX(SORT(FILTER({'$tab'!A4:A, '$tab'!P4:P}, '$tab'!F4:F=TRUE, ISNUMBER('$tab'!P4:P)), 2, TRUE), 1, 2) < TODAY(),
        //   INDEX(SORT(FILTER(...)), 1, 1) & " (" & TEXT(...) & " - Overdue)",
        //   INDEX(SORT(FILTER(...)), 1, 1) & " (" & TEXT(...) & ")"), "None upcoming")
        data class Candidate(val name: String, val dateSerial: Int, val date: LocalDate)

        val filtered = rows.mapNotNull { row ->
            val name = row.getOrNull(SheetSchemaConstants.COL_INDEX_SUB_NAME)?.toString().orEmpty()
            val active = row.getOrNull(SheetSchemaConstants.COL_INDEX_SUB_ACTIVE) as? Boolean ?: false
            val pVal = row.getOrNull(SheetSchemaConstants.COL_INDEX_SUB_CALCULATED_NEXT_DUE)
            val dateSerial = (pVal as? Number)?.toInt() ?: pVal?.toString()?.toIntOrNull()
            if (active && dateSerial != null && dateSerial > 0) {
                val date = DateSerialUtils.fromDateSerial(dateSerial)
                Candidate(name, dateSerial, date)
            } else {
                null
            }
        }

        if (filtered.isEmpty()) return "None upcoming"

        val sorted = filtered.sortedBy { it.dateSerial }
        val earliest = sorted.first()
        val ddMmm = earliest.date.format(java.time.format.DateTimeFormatter.ofPattern("dd MMM"))

        return if (earliest.date.isBefore(todayDate)) {
            "${earliest.name} ($ddMmm - Overdue)"
        } else {
            "${earliest.name} ($ddMmm)"
        }
    }

    // 1. Began three months ago and paid every cycle (shows the next one)
    @Test
    fun testBeganThreeMonthsAgo_paidEveryCycle_showsNextUpcoming() {
        val anchor = LocalDate.of(2026, 8, 15)
        val sub = Subscription(
            id = "sub_netflix",
            name = "Netflix",
            amount = 649.0,
            frequency = SubscriptionFrequency.MONTHLY,
            anchorEpochDay = anchor.toEpochDay(),
            account = "HDFC Credit Card",
            active = true
        )

        // Aug 15, Sep 15, Oct 15, Nov 15 are paid. Next upcoming cycle is Dec 15.
        // There are no open cycles in DUE or NEEDS_REVIEW.
        val openCycles = emptyList<Long>()

        val nextDue = SubscriptionNextDueCalculator.calculateNextDueEpochDay(
            sub = sub,
            openCycleEpochDays = openCycles,
            todayEpochDay = todayEpochDay,
            scheduleUseCase = scheduleUseCase
        )

        val expectedNextDate = LocalDate.of(2026, 12, 15)
        assertEquals(expectedNextDate.toEpochDay(), nextDue)

        val row = SheetProvisioner.buildSubscriptionRowValues(
            sub = sub,
            row1BasedIndex = 4,
            year = 2026,
            calculatedNextDueEpochDay = nextDue
        )

        assertEquals(16, row.size)
        val expectedSerial = DateSerialUtils.toDateSerial(expectedNextDate)
        assertEquals(expectedSerial, row[SheetSchemaConstants.COL_INDEX_SUB_CALCULATED_NEXT_DUE])

        val display = evaluateFormulaOnSheetRows(listOf(row))
        assertEquals("Netflix (15 Dec)", display)
        assertFalse("Must not be marked overdue", display.contains("Overdue"))
    }

    // 2. One missed cycle (shows it, overdue)
    @Test
    fun testOneMissedCycle_showsOverdue() {
        val anchor = LocalDate.of(2026, 1, 10)
        val sub = Subscription(
            id = "sub_spotify",
            name = "Spotify",
            amount = 119.0,
            frequency = SubscriptionFrequency.MONTHLY,
            anchorEpochDay = anchor.toEpochDay(),
            account = "UPI",
            active = true
        )

        // Nov 10 cycle was missed and is still open (unpaid). Nov 10 < Nov 20 (today).
        val missedCycle = LocalDate.of(2026, 11, 10).toEpochDay()
        val openCycles = listOf(missedCycle)

        val nextDue = SubscriptionNextDueCalculator.calculateNextDueEpochDay(
            sub = sub,
            openCycleEpochDays = openCycles,
            todayEpochDay = todayEpochDay,
            scheduleUseCase = scheduleUseCase
        )

        assertEquals(missedCycle, nextDue)

        val row = SheetProvisioner.buildSubscriptionRowValues(
            sub = sub,
            row1BasedIndex = 4,
            year = 2026,
            calculatedNextDueEpochDay = nextDue
        )

        assertEquals(16, row.size)
        val expectedSerial = DateSerialUtils.toDateSerial(LocalDate.of(2026, 11, 10))
        assertEquals(expectedSerial, row[SheetSchemaConstants.COL_INDEX_SUB_CALCULATED_NEXT_DUE])

        val display = evaluateFormulaOnSheetRows(listOf(row))
        assertEquals("Spotify (10 Nov - Overdue)", display)
        assertTrue("Must be marked overdue", display.contains("Overdue"))
    }

    // 3. Dismissed cycle (shows upcoming)
    @Test
    fun testDismissedCycle_showsUpcoming() {
        val anchor = LocalDate.of(2026, 1, 10)
        val sub = Subscription(
            id = "sub_gym",
            name = "Gym Membership",
            amount = 2000.0,
            frequency = SubscriptionFrequency.MONTHLY,
            anchorEpochDay = anchor.toEpochDay(),
            account = "HDFC Bank",
            active = true
        )

        // The Nov 10 cycle was dismissed (SKIPPED). So it is not in open cycles.
        // Only upcoming open cycles exist or fallback to schedule.
        val openCycles = emptyList<Long>()

        val nextDue = SubscriptionNextDueCalculator.calculateNextDueEpochDay(
            sub = sub,
            openCycleEpochDays = openCycles,
            todayEpochDay = todayEpochDay,
            scheduleUseCase = scheduleUseCase
        )

        val expectedNext = LocalDate.of(2026, 12, 10)
        assertEquals(expectedNext.toEpochDay(), nextDue)

        val row = SheetProvisioner.buildSubscriptionRowValues(
            sub = sub,
            row1BasedIndex = 4,
            year = 2026,
            calculatedNextDueEpochDay = nextDue
        )

        assertEquals(16, row.size)
        val expectedSerial = DateSerialUtils.toDateSerial(expectedNext)
        assertEquals(expectedSerial, row[SheetSchemaConstants.COL_INDEX_SUB_CALCULATED_NEXT_DUE])

        val display = evaluateFormulaOnSheetRows(listOf(row))
        assertEquals("Gym Membership (10 Dec)", display)
        assertFalse("Must not be marked overdue", display.contains("Overdue"))
    }

    // 4. Paused subscription (empty value written, never shows)
    @Test
    fun testPausedSubscription_writesEmptyAndNeverShows() {
        val anchor = LocalDate.of(2026, 1, 5)
        val sub = Subscription(
            id = "sub_newspaper",
            name = "Morning Newspaper",
            amount = 350.0,
            frequency = SubscriptionFrequency.MONTHLY,
            anchorEpochDay = anchor.toEpochDay(),
            account = "Cash",
            active = false // Paused
        )

        val openCycles = listOf(LocalDate.of(2026, 11, 5).toEpochDay())

        val nextDue = SubscriptionNextDueCalculator.calculateNextDueEpochDay(
            sub = sub,
            openCycleEpochDays = openCycles,
            todayEpochDay = todayEpochDay,
            scheduleUseCase = scheduleUseCase
        )

        assertNull("Paused subscription must return null next due", nextDue)

        val row = SheetProvisioner.buildSubscriptionRowValues(
            sub = sub,
            row1BasedIndex = 4,
            year = 2026,
            calculatedNextDueEpochDay = nextDue
        )

        assertEquals(16, row.size)
        assertEquals("", row[SheetSchemaConstants.COL_INDEX_SUB_CALCULATED_NEXT_DUE])

        val display = evaluateFormulaOnSheetRows(listOf(row))
        assertEquals("None upcoming", display)
    }

    // 5. Two overdue cycles (shows the oldest overdue)
    @Test
    fun testTwoOverdueCycles_showsOldestOverdue() {
        val anchor = LocalDate.of(2026, 1, 10)
        val sub = Subscription(
            id = "sub_broadband",
            name = "Broadband",
            amount = 999.0,
            frequency = SubscriptionFrequency.MONTHLY,
            anchorEpochDay = anchor.toEpochDay(),
            account = "Axis Bank",
            active = true
        )

        // Two cycles missed: Oct 10 and Nov 10
        val oct10 = LocalDate.of(2026, 10, 10).toEpochDay()
        val nov10 = LocalDate.of(2026, 11, 10).toEpochDay()
        val openCycles = listOf(nov10, oct10) // unordered

        val nextDue = SubscriptionNextDueCalculator.calculateNextDueEpochDay(
            sub = sub,
            openCycleEpochDays = openCycles,
            todayEpochDay = todayEpochDay,
            scheduleUseCase = scheduleUseCase
        )

        // Must pick the oldest overdue date: Oct 10
        assertEquals(oct10, nextDue)

        val row = SheetProvisioner.buildSubscriptionRowValues(
            sub = sub,
            row1BasedIndex = 4,
            year = 2026,
            calculatedNextDueEpochDay = nextDue
        )

        val expectedSerial = DateSerialUtils.toDateSerial(LocalDate.of(2026, 10, 10))
        assertEquals(expectedSerial, row[SheetSchemaConstants.COL_INDEX_SUB_CALCULATED_NEXT_DUE])

        val display = evaluateFormulaOnSheetRows(listOf(row))
        assertEquals("Broadband (10 Oct - Overdue)", display)
    }

    // 6. None (shows 'None upcoming')
    @Test
    fun testNoSubscriptions_showsNoneUpcoming() {
        val display = evaluateFormulaOnSheetRows(emptyList())
        assertEquals("None upcoming", display)
    }

    // 7. Due today (shows upcoming, not overdue)
    @Test
    fun testDueToday_showsUpcomingNotOverdue() {
        val anchor = LocalDate.of(2026, 1, 20)
        val sub = Subscription(
            id = "sub_cloud",
            name = "Cloud Storage",
            amount = 130.0,
            frequency = SubscriptionFrequency.MONTHLY,
            anchorEpochDay = anchor.toEpochDay(),
            account = "Google Pay",
            active = true
        )

        // Cycle due today (Nov 20)
        val todayCycle = fixedToday.toEpochDay()
        val openCycles = listOf(todayCycle)

        val nextDue = SubscriptionNextDueCalculator.calculateNextDueEpochDay(
            sub = sub,
            openCycleEpochDays = openCycles,
            todayEpochDay = todayEpochDay,
            scheduleUseCase = scheduleUseCase
        )

        assertEquals(todayCycle, nextDue)

        val row = SheetProvisioner.buildSubscriptionRowValues(
            sub = sub,
            row1BasedIndex = 4,
            year = 2026,
            calculatedNextDueEpochDay = nextDue
        )

        val expectedSerial = DateSerialUtils.toDateSerial(fixedToday)
        assertEquals(expectedSerial, row[SheetSchemaConstants.COL_INDEX_SUB_CALCULATED_NEXT_DUE])

        val display = evaluateFormulaOnSheetRows(listOf(row))
        assertEquals("Cloud Storage (20 Nov)", display)
        assertFalse("Due today must not be marked overdue", display.contains("Overdue"))
    }

    // 8. Upgrade of an old workbook (adds Column P, formats DATE, hides cols 14..16)
    @Test
    fun testUpgradeOldWorkbook_addsColumnP_andUpdatesFormula() {
        val oldSheetId = 12
        val repairRequests = SheetProvisioner.buildSubscriptionsTitleRepairRequests(sheetId = oldSheetId)

        // 1. Grid size must ensure 16 columns
        val gridUpdate = repairRequests.firstOrNull { it.containsKey("updateSheetProperties") }
        assertNotNull("Must update grid properties", gridUpdate)
        @Suppress("UNCHECKED_CAST")
        val gridProps = (gridUpdate!!["updateSheetProperties"] as Map<String, Any?>)["properties"] as Map<String, Any?>
        @Suppress("UNCHECKED_CAST")
        val gridPropsMap = gridProps["gridProperties"] as Map<String, Any?>
        assertEquals(SheetSchemaConstants.SUBSCRIPTIONS_COLUMN_COUNT, gridPropsMap["columnCount"])

        // 2. Must add header for Column P at Row 3 (index 2), Col 15
        val headerUpdates = repairRequests.filter { it.containsKey("updateCells") }
        val colPHeaderUpdate = headerUpdates.firstOrNull { req ->
            @Suppress("UNCHECKED_CAST")
            val start = (req["updateCells"] as Map<String, Any?>)["start"] as? Map<String, Any?>
            start?.get("rowIndex") == 2 && start["columnIndex"] == SheetSchemaConstants.COL_INDEX_SUB_CALCULATED_NEXT_DUE
        }
        assertNotNull("Must write Column P header", colPHeaderUpdate)

        // 3. Must hide columns 14..16 (startIndex 14, endIndex 16)
        val hideReq = repairRequests.firstOrNull { req ->
            val updateDim = req["updateDimensionProperties"] as? Map<String, Any?>
            val range = updateDim?.get("range") as? Map<String, Any?>
            range?.get("dimension") == "COLUMNS" &&
                range["startIndex"] == SheetSchemaConstants.COL_INDEX_SUB_ID &&
                range["endIndex"] == SheetSchemaConstants.COL_INDEX_SUB_CALCULATED_NEXT_DUE + 1
        }
        assertNotNull("Must hide columns from index 14 to 16", hideReq)

        // 4. Dashboard formula reads Column P
        val formula = DashboardFormulaBuilder.buildNextDueSubscriptionFormula()
        assertTrue("Formula must read Column P", formula.contains("'Subscriptions'!P4:P"))
        assertTrue("Formula must read Active Column F", formula.contains("'Subscriptions'!F4:F=TRUE"))
        assertTrue("Formula must compare with TODAY()", formula.contains("TODAY()"))
    }
}
