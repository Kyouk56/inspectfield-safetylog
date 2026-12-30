package com.safetylog.app.ui.equipment

import com.safetylog.app.data.dao.EquipmentDao
import com.safetylog.app.data.dao.EquipmentWithLatestInspection
import com.safetylog.app.data.model.EquipmentItem
import com.safetylog.app.domain.ChecklistRegistry
import com.safetylog.app.domain.EntitlementManager
import com.safetylog.app.domain.FreeQuotaStore
import com.safetylog.app.domain.StoredQuota
import com.safetylog.app.util.ReviewSchedule
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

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

    @Test
    fun newAssetDefaultChecklistMatchesClassifierForDefaultType() {
        val state = EquipmentFormUiState()
        assertEquals(
            ChecklistRegistry.getChecklistForType(state.equipmentType).categoryName,
            state.assignedChecklist
        )
        assertEquals("Fire Extinguisher", state.assignedChecklist)
    }

    @Test
    fun existingAssetWithBlankReviewDateUsesItsOwnFrequency() {
        val dao = FakeEquipmentDao(
            mutableListOf(
                EquipmentItem(
                    id = 9L,
                    tagId = "FE-9",
                    locationDescription = "Dock",
                    equipmentType = "10lb ABC Dry Chemical",
                    reviewFrequency = "Quarterly",
                    assignedReviewDate = ""
                )
            )
        )
        val vm = EquipmentFormViewModel(9L, dao, null, canMutate = { true })
        assertEquals("Quarterly", vm.uiState.value.reviewFrequency)
        assertEquals(ReviewSchedule.nextReview("Quarterly").first, vm.uiState.value.assignedReviewDate)
    }

    @Test
    fun saveWithoutVerifiedSessionIsRejectedWithClearMessage() {
        val dao = FakeEquipmentDao()
        val vm = EquipmentFormViewModel(null, dao, null, canMutate = { false })
        vm.onTagIdChanged("FE-100")
        vm.onLocationChanged("Main Hallway")

        vm.saveEquipment()

        assertEquals(EquipmentFormViewModel.MUTATION_BLOCKED_MESSAGE, vm.uiState.value.errorMessage)
        assertTrue(
            "message must tell the user to reconnect and sign in",
            vm.uiState.value.errorMessage!!.contains("Reconnect and sign in")
        )
        assertFalse(vm.uiState.value.isSavedSuccess)
        assertTrue("nothing may be persisted without a verified session", dao.items().isEmpty())
    }

    @Test
    fun duplicateTagShowsFriendlyErrorInsteadOfPersisting() {
        val dao = FakeEquipmentDao(
            mutableListOf(
                EquipmentItem(
                    id = 3L,
                    tagId = "FE-1",
                    locationDescription = "East Hallway",
                    equipmentType = "10lb ABC Dry Chemical"
                )
            )
        )
        val vm = EquipmentFormViewModel(null, dao, null, canMutate = { true })
        vm.onTagIdChanged("  fe-1 ")
        vm.onLocationChanged("West Hallway")

        vm.saveEquipment()

        assertEquals("Tag ID 'FE-1' is already registered.", vm.uiState.value.errorMessage)
        assertEquals("duplicate save must not insert a second row", 1, dao.items().size)
        assertFalse(vm.uiState.value.isSavedSuccess)
    }

    @Test
    fun invalidReviewDateIsRejectedWithoutPersistingOrSilentFallback() {
        val dao = FakeEquipmentDao()
        val vm = EquipmentFormViewModel(null, dao, null, canMutate = { true })
        vm.onTagIdChanged("FE-101")
        vm.onLocationChanged("Main Hallway")
        vm.onAssignedReviewDateChanged("")
        vm.saveEquipment()

        assertEquals(true, vm.uiState.value.reviewScheduleInvalid)
        assertTrue(vm.uiState.value.errorMessage!!.contains("valid review date"))
        assertFalse(vm.uiState.value.isSavedSuccess)
        assertFalse(vm.uiState.value.isSaving)
        assertTrue("nothing may be persisted with an invalid review date", dao.items().isEmpty())
    }

    @Test
    fun roleWithoutAssetManagementCannotSave() {
        val dao = FakeEquipmentDao()
        val vm = EquipmentFormViewModel(null, dao, null, canMutate = { true }, canManageAssets = { false })
        vm.onTagIdChanged("FE-102")
        vm.onLocationChanged("West Hallway")
        vm.saveEquipment()

        assertEquals(EquipmentFormViewModel.ROLE_BLOCKED_MESSAGE, vm.uiState.value.errorMessage)
        assertFalse(vm.uiState.value.isSavedSuccess)
        assertTrue(dao.items().isEmpty())
    }

    @Test
    fun validSaveCompletesWithoutLeavingIsSavingStuck() {
        val dao = FakeEquipmentDao()
        val vm = EquipmentFormViewModel(null, dao, null, canMutate = { true })
        vm.onTagIdChanged("fe-103")
        vm.onLocationChanged("Dock")
        vm.saveEquipment()

        assertTrue(vm.uiState.value.isSavedSuccess)
        assertFalse(vm.uiState.value.isSaving)
        assertEquals(1, dao.items().size)
        assertEquals("FE-103", dao.items().first().tagId)
        assertTrue(vm.uiState.value.errorMessage == null)
    }

    private class InMemoryQuotaStore : FreeQuotaStore {
        var stored = StoredQuota(null, 0)
        override fun read(): StoredQuota = stored
        override fun write(monthKey: String, count: Int) {
            stored = StoredQuota(monthKey, count)
        }
    }

    private fun newQuotaManager(dao: FakeEquipmentDao, store: InMemoryQuotaStore): EntitlementManager {
        val utc = TimeZone.getTimeZone("UTC")
        val now = Calendar.getInstance(utc).apply {
            clear()
            set(2027, Calendar.JANUARY, 15, 12, 0, 0)
        }.timeInMillis
        return EntitlementManager(dao, store, { now }, utc)
    }

    @Test
    fun freeUserCanRegisterFiveNewAssetsPerMonthThenSixthIsBlockedWithPaywall() {
        val dao = FakeEquipmentDao()
        val store = InMemoryQuotaStore()
        val manager = newQuotaManager(dao, store)

        for (i in 1..5) {
            val vm = EquipmentFormViewModel(
                equipmentId = null,
                equipmentDao = dao,
                reminderManager = null,
                canMutate = { true },
                canManageAssets = { true },
                entitlementManager = manager,
                isProUser = { false }
            )
            vm.onTagIdChanged("FE-10$i")
            vm.onLocationChanged("Hall $i")
            vm.saveEquipment()
            assertTrue("asset $i should save", vm.uiState.value.isSavedSuccess)
        }
        assertEquals(5, dao.items().size)
        assertEquals(5, store.stored.count)

        val blockedVm = EquipmentFormViewModel(
            equipmentId = null,
            equipmentDao = dao,
            reminderManager = null,
            canMutate = { true },
            canManageAssets = { true },
            entitlementManager = manager,
            isProUser = { false }
        )
        blockedVm.onTagIdChanged("FE-106")
        blockedVm.onLocationChanged("Hall 6")
        blockedVm.saveEquipment()

        assertEquals(EquipmentFormViewModel.ASSET_QUOTA_BLOCKED_MESSAGE, blockedVm.uiState.value.errorMessage)
        assertTrue("quota block should open the upgrade paywall", blockedVm.uiState.value.showPaywall)
        assertFalse(blockedVm.uiState.value.isSavedSuccess)
        assertFalse(blockedVm.uiState.value.isSaving)
        assertEquals("6th asset must not be inserted", 5, dao.items().size)
    }

    @Test
    fun proUserCanRegisterAssetsBeyondMonthlyFreeLimit() {
        val dao = FakeEquipmentDao()
        val store = InMemoryQuotaStore()
        val manager = newQuotaManager(dao, store)
        runBlocking { manager.recordEquipmentCreations(5) }

        val vm = EquipmentFormViewModel(
            equipmentId = null,
            equipmentDao = dao,
            reminderManager = null,
            canMutate = { true },
            canManageAssets = { true },
            entitlementManager = manager,
            isProUser = { true }
        )
        vm.onTagIdChanged("FE-201")
        vm.onLocationChanged("Dock")
        vm.saveEquipment()

        assertTrue(vm.uiState.value.isSavedSuccess)
        assertEquals(1, dao.items().size)
        assertEquals("Pro registrations must not consume the free counter", 5, store.stored.count)
    }

    @Test
    fun editingExistingAssetIsNeverBlockedByAssetQuota() {
        val dao = FakeEquipmentDao(
            mutableListOf(
                EquipmentItem(
                    id = 7L,
                    tagId = "FE-7",
                    locationDescription = "Stair B",
                    equipmentType = "10lb ABC Dry Chemical"
                )
            )
        )
        val store = InMemoryQuotaStore()
        val manager = newQuotaManager(dao, store)
        runBlocking { manager.recordEquipmentCreations(5) }

        val vm = EquipmentFormViewModel(
            equipmentId = 7L,
            equipmentDao = dao,
            reminderManager = null,
            canMutate = { true },
            canManageAssets = { true },
            entitlementManager = manager,
            isProUser = { false }
        )
        vm.onLocationChanged("Stair C")
        vm.saveEquipment()

        assertTrue("editing an existing asset must stay allowed at quota", vm.uiState.value.isSavedSuccess)
        assertTrue(vm.uiState.value.errorMessage == null)
        assertEquals(5, store.stored.count)
    }

    private class FakeEquipmentDao(
        private val items: MutableList<EquipmentItem> = mutableListOf()
    ) : EquipmentDao {
        private var nextId = 1L
        fun items(): List<EquipmentItem> = items
        override fun getEquipmentSummaries(): Flow<List<EquipmentWithLatestInspection>> = flowOf(emptyList())
        override suspend fun upsertEquipment(item: EquipmentItem): Long {
            // Mimics Room @Upsert: insert returns the new rowId, update returns -1L.
            return if (item.id == 0L) {
                val id = nextId++
                items.add(item.copy(id = id))
                id
            } else {
                val index = items.indexOfFirst { it.id == item.id }
                if (index >= 0) items[index] = item else items.add(item)
                -1L
            }
        }
        override suspend fun updateEquipment(item: EquipmentItem) = Unit
        override suspend fun getEquipmentById(id: Long): EquipmentItem? = items.find { it.id == id }
        override suspend fun getEquipmentByTag(tagId: String): EquipmentItem? =
            items.find { it.tagId.equals(tagId, ignoreCase = true) }
        override suspend fun getAllEquipment(): List<EquipmentItem> = items
        override suspend fun deleteEquipment(item: EquipmentItem) {
            items.removeAll { it.id == item.id }
        }
    }
}
