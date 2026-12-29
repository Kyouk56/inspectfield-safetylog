package com.safetylog.app.ui.dashboard

import com.safetylog.app.data.dao.EquipmentWithLatestInspection
import com.safetylog.app.data.model.EquipmentItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DashboardDueStatusTest {

    private fun summary(
        id: Long,
        nextReviewTimestamp: Long,
        lastInspection: Long? = 100L
    ) = EquipmentWithLatestInspection(
        equipment = EquipmentItem(
            id = id,
            tagId = "FE-$id",
            locationDescription = "Hall",
            equipmentType = "10kg",
            nextReviewTimestamp = nextReviewTimestamp
        ),
        lastInspectionDate = lastInspection,
        lastInspectionStatus = "PASSED"
    )

    @Test
    fun dueCountAndDueFilterUseTheStateClockSnapshot() {
        // Assets: #1 due at 1000, #2 due at 5000, #3 never inspected.
        val list = listOf(
            summary(1, nextReviewTimestamp = 1000L),
            summary(2, nextReviewTimestamp = 5000L),
            summary(3, nextReviewTimestamp = 9000L, lastInspection = null)
        )

        val beforeDue = DashboardUiState(equipmentList = list, nowMillis = 500L)
        // #1 not yet due (1000 > 500), #3 always due (never inspected).
        assertEquals(1, beforeDue.dueCount)
        val dueIdsBefore = beforeDue.copy(activeFilter = FilterStatus.DUE).filteredList.map { it.equipment.id }
        assertEquals(listOf(3L), dueIdsBefore)

        // Once the minute ticker advances nowMillis past #1's due timestamp it flips to due
        // without any equipment row changing (live OVERDUE updates while the screen is open).
        val afterDue = DashboardUiState(equipmentList = list, nowMillis = 1500L)
        assertEquals(2, afterDue.dueCount)
        val dueIdsAfter = afterDue.copy(activeFilter = FilterStatus.DUE).filteredList.map { it.equipment.id }
        assertEquals(listOf(1L, 3L), dueIdsAfter)

        val muchLater = DashboardUiState(equipmentList = list, nowMillis = 10_000L)
        assertEquals(3, muchLater.dueCount)
        assertTrue(muchLater.copy(activeFilter = FilterStatus.DUE).filteredList.all { it.equipment.nextReviewTimestamp in 1..10_000L || it.lastInspectionDate == null })
    }

    @Test
    fun defaultNowMillisIsPopulatedSoCountsAreNotStaleOnConstruction() {
        val state = DashboardUiState(equipmentList = emptyList())
        assertEquals(0, state.dueCount)
        assertTrue(state.nowMillis > 0L)
    }
}
