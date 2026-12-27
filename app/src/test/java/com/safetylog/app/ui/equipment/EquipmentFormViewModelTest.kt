package com.safetylog.app.ui.equipment

import com.safetylog.app.data.dao.EquipmentDao
import com.safetylog.app.data.dao.EquipmentWithLatestInspection
import com.safetylog.app.data.model.EquipmentItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class EquipmentFormViewModelTest {

    @Before
    fun setUp() {
        // viewModelScope (used by loadExistingEquipment) needs a Main dispatcher.
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun checklistFollowsEquipmentTypeUntilUserPicksOne() {
        val vm = EquipmentFormViewModel(null, FakeEquipmentDao(), null, canMutate = { true })

        vm.onEquipmentTypeChanged("AED Wall Cabinet")
        assertEquals("Automated External Defibrillator", vm.uiState.value.assignedChecklist)
        assertFalse(vm.uiState.value.isChecklistManuallySelected)

        vm.onEquipmentTypeChanged("Emergency Exit Light")
        assertEquals("Emergency & Exit Lighting", vm.uiState.value.assignedChecklist)
    }

    @Test
    fun manualChecklistSelectionSurvivesEquipmentTypeEdits() {
        val vm = EquipmentFormViewModel(null, FakeEquipmentDao(), null, canMutate = { true })

        vm.onAssignedChecklistChanged("Fire Door Assembly")
        assertTrue(vm.uiState.value.isChecklistManuallySelected)

        vm.onEquipmentTypeChanged("AED Wall Cabinet")
        assertEquals("Fire Door Assembly", vm.uiState.value.assignedChecklist)

        vm.onEquipmentTypeChanged("Emergency Exit Light")
        assertEquals("Fire Door Assembly", vm.uiState.value.assignedChecklist)
    }

    @Test
    fun existingAssetWithCustomChecklistKeepsItAcrossTypeEdits() {
        val dao = FakeEquipmentDao(
            mutableListOf(
                EquipmentItem(
                    id = 7L,
                    tagId = "FD-1",
                    locationDescription = "Stair B",
                    equipmentType = "Fire Door",
                    assignedChecklist = "Fire Extinguisher"
                )
            )
        )
        val vm = EquipmentFormViewModel(7L, dao, null, canMutate = { true })
        assertEquals("Fire Extinguisher", vm.uiState.value.assignedChecklist)
        assertTrue(vm.uiState.value.isChecklistManuallySelected)

        vm.onEquipmentTypeChanged("Emergency Exit Light")
        assertEquals("Fire Extinguisher", vm.uiState.value.assignedChecklist)
    }

    @Test
    fun existingAssetWithSuggestedChecklistStillFollowsTypeEdits() {
        val dao = FakeEquipmentDao(
            mutableListOf(
                EquipmentItem(
                    id = 8L,
                    tagId = "FE-2",
                    locationDescription = "Hall",
                    equipmentType = "Fire Extinguisher",
                    assignedChecklist = "Fire Extinguisher"
                )
            )
        )
        val vm = EquipmentFormViewModel(8L, dao, null, canMutate = { true })
        assertFalse(vm.uiState.value.isChecklistManuallySelected)

        vm.onEquipmentTypeChanged("AED Wall Cabinet")
        assertEquals("Automated External Defibrillator", vm.uiState.value.assignedChecklist)
    }

    private class FakeEquipmentDao(
        private val items: MutableList<EquipmentItem> = mutableListOf()
    ) : EquipmentDao {
        override fun getEquipmentSummaries(): Flow<List<EquipmentWithLatestInspection>> = flowOf(emptyList())
        override suspend fun upsertEquipment(item: EquipmentItem): Long {
            items.add(item)
            return items.size.toLong()
        }
        override suspend fun updateEquipment(item: EquipmentItem) = Unit
        override suspend fun getEquipmentById(id: Long): EquipmentItem? = items.find { it.id == id }
        override suspend fun getEquipmentByTag(tagId: String): EquipmentItem? = items.find { it.tagId == tagId }
        override suspend fun getAllEquipment(): List<EquipmentItem> = items
        override suspend fun deleteEquipment(item: EquipmentItem) {
            items.remove(item)
        }
    }
}
