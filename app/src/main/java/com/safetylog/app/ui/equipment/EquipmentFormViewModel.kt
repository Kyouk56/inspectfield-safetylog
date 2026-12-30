package com.safetylog.app.ui.equipment

import android.content.Intent
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.safetylog.app.data.dao.EquipmentDao
import com.safetylog.app.data.model.EquipmentItem
import com.safetylog.app.data.reminder.InspectionReminderManager
import com.safetylog.app.domain.ChecklistRegistry
import com.safetylog.app.domain.EntitlementManager
import com.safetylog.app.util.ReviewSchedule
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.*

/** Default type for a new asset; its checklist is derived from the classifier so the two agree. */
internal const val DEFAULT_NEW_ASSET_TYPE = "10lb ABC Dry Chemical"

@androidx.compose.runtime.Immutable
data class EquipmentFormUiState(
    val id: Long = 0,
    val tagId: String = "",
    val locationDescription: String = "",
    val equipmentType: String = DEFAULT_NEW_ASSET_TYPE,
    val serialNumber: String = "",
    val installDate: String = "",
    val assignedChecklist: String = ChecklistRegistry.getChecklistForType(DEFAULT_NEW_ASSET_TYPE).categoryName,
    // True once the checklist is a deliberate choice (user-picked or saved on the asset), so
    // equipment-type edits stop re-suggesting a checklist over it.
    val isChecklistManuallySelected: Boolean = false,
    val reviewFrequency: String = "Monthly",
    val assignedReviewDate: String = "",
    val assignedReviewTime: String = "09:00 AM",
    val reminderEnabled: Boolean = true,
    val reminderLeadDays: Int = 1, // 0 = day of, 1 = 1 day before, 3 = 3 days before
    val isEditing: Boolean = false,
    val isLoading: Boolean = false,
    val isSaving: Boolean = false,
    val isSavedSuccess: Boolean = false,
    val reviewScheduleInvalid: Boolean = false,
    val showPaywall: Boolean = false,
    val errorMessage: String? = null
)

class EquipmentFormViewModel(
    private val equipmentId: Long?,
    private val equipmentDao: EquipmentDao,
    private val reminderManager: InspectionReminderManager? = null,
    private val canMutate: () -> Boolean,
    private val canManageAssets: () -> Boolean = { true },
    private val entitlementManager: EntitlementManager? = null,
    private val isProUser: () -> Boolean = { false }
) : ViewModel() {

    private val dateFormat = SimpleDateFormat(ReviewSchedule.DATE_PATTERN, Locale.US)

    private val _uiState = MutableStateFlow(
        EquipmentFormUiState(
            assignedReviewDate = calculateDefaultReviewDate("Monthly")
        )
    )
    val uiState: StateFlow<EquipmentFormUiState> = _uiState.asStateFlow()

    init {
        if (equipmentId != null && equipmentId > 0) {
            loadExistingEquipment(equipmentId)
        }
    }

    private fun calculateDefaultReviewDate(frequency: String): String =
        ReviewSchedule.nextReview(frequency).first

    private fun loadExistingEquipment(id: Long) {
        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true) }
            val item = equipmentDao.getEquipmentById(id)
            if (item != null) {
                val suggestedChecklist = ChecklistRegistry.getChecklistForType(item.equipmentType).categoryName
                val loadedChecklist = item.assignedChecklist.ifBlank { suggestedChecklist }
                val loadedFrequency = item.reviewFrequency.ifBlank { "Monthly" }
                _uiState.update {
                    it.copy(
                        id = item.id,
                        tagId = item.tagId,
                        locationDescription = item.locationDescription,
                        equipmentType = item.equipmentType,
                        serialNumber = item.serialNumber,
                        installDate = item.installDate ?: "",
                        assignedChecklist = loadedChecklist,
                        // A saved checklist that differs from the type's suggestion was chosen
                        // deliberately, so later type edits must not replace it.
                        isChecklistManuallySelected = !loadedChecklist.equals(suggestedChecklist, ignoreCase = true),
                        reviewFrequency = loadedFrequency,
                        assignedReviewDate = item.assignedReviewDate.ifBlank { calculateDefaultReviewDate(loadedFrequency) },
                        assignedReviewTime = item.assignedReviewTime.ifBlank { "09:00 AM" },
                        reminderEnabled = item.reminderEnabled,
                        reminderLeadDays = item.reminderLeadDays,
                        isEditing = true,
                        isLoading = false
                    )
                }
            } else {
                _uiState.update { it.copy(isLoading = false) }
            }
        }
    }

    fun onTagIdChanged(tagId: String) {
        _uiState.update { it.copy(tagId = tagId, errorMessage = null) }
    }

    fun onLocationChanged(location: String) {
        _uiState.update { it.copy(locationDescription = location, errorMessage = null) }
    }

    fun onEquipmentTypeChanged(type: String) {
        val protocol = ChecklistRegistry.getChecklistForType(type).categoryName
        _uiState.update {
            it.copy(
                equipmentType = type,
                assignedChecklist = if (it.isChecklistManuallySelected) it.assignedChecklist else protocol
            )
        }
    }

    fun onAssignedChecklistChanged(checklistCategory: String) {
        _uiState.update {
            it.copy(
                assignedChecklist = checklistCategory,
                isChecklistManuallySelected = true
            )
        }
    }

    fun onReviewFrequencyChanged(frequency: String) {
        _uiState.update {
            it.copy(
                reviewFrequency = frequency,
                assignedReviewDate = calculateDefaultReviewDate(frequency),
                reviewScheduleInvalid = false
            )
        }
    }

    fun onAssignedReviewDateChanged(date: String) {
        _uiState.update { it.copy(assignedReviewDate = date, reviewScheduleInvalid = false) }
    }

    fun setReviewDateOffsetDays(days: Int) {
        val cal = Calendar.getInstance()
        cal.add(Calendar.DAY_OF_YEAR, days)
        _uiState.update { it.copy(assignedReviewDate = dateFormat.format(cal.time), reviewScheduleInvalid = false) }
    }

    fun onAssignedReviewTimeChanged(time: String) {
        _uiState.update { it.copy(assignedReviewTime = time, reviewScheduleInvalid = false) }
    }

    fun onSerialNumberChanged(serial: String) {
        _uiState.update { it.copy(serialNumber = serial) }
    }

    fun onInstallDateChanged(date: String) {
        _uiState.update { it.copy(installDate = date) }
    }

    fun onReminderEnabledChanged(enabled: Boolean) {
        _uiState.update { it.copy(reminderEnabled = enabled) }
    }

    fun onReminderLeadDaysChanged(leadDays: Int) {
        _uiState.update { it.copy(reminderLeadDays = leadDays) }
    }

    fun getCalendarIntent(): Intent? {
        val state = _uiState.value
        val timestamp = ReviewSchedule.timestampFor(state.assignedReviewDate, state.assignedReviewTime)
            ?: return null
        val item = EquipmentItem(
            id = state.id,
            tagId = state.tagId.ifBlank { "ASSET" },
            locationDescription = state.locationDescription.ifBlank { "Field Location" },
            equipmentType = state.equipmentType,
            assignedChecklist = state.assignedChecklist,
            reviewFrequency = state.reviewFrequency,
            assignedReviewDate = state.assignedReviewDate,
            assignedReviewTime = state.assignedReviewTime,
            nextReviewTimestamp = timestamp,
            reminderEnabled = state.reminderEnabled,
            reminderLeadDays = state.reminderLeadDays
        )
        return reminderManager?.createCalendarIntent(item)
    }

    fun clearError() {
        _uiState.update { it.copy(errorMessage = null) }
    }

    fun openPaywall() {
        _uiState.update { it.copy(showPaywall = true) }
    }

    fun dismissPaywall() {
        _uiState.update { it.copy(showPaywall = false) }
    }

    fun saveEquipment() {
        val state = _uiState.value
        // Double-tap guard: ignore taps while a save is already in flight.
        if (state.isSaving) return
        if (!canMutate()) {
            // The gate fails closed offline or without a fresh signed snapshot, so point
            // the user at reconnecting/signing in rather than blaming their role.
            _uiState.update { it.copy(errorMessage = MUTATION_BLOCKED_MESSAGE) }
            return
        }
        if (!canManageAssets()) {
            _uiState.update { it.copy(errorMessage = ROLE_BLOCKED_MESSAGE) }
            return
        }
        if (state.tagId.isBlank()) {
            _uiState.update { it.copy(errorMessage = "Tag ID / Asset ID is required (e.g. FE-101)") }
            return
        }
        if (state.locationDescription.isBlank()) {
            _uiState.update { it.copy(errorMessage = "Location description is required (e.g. East Hallway)") }
            return
        }
        // Strict validation: never persist a corrupt raw date or silently fall back to a
        // fake default. The due date + time must parse via the shared schedule helper.
        val timestamp = ReviewSchedule.timestampFor(state.assignedReviewDate, state.assignedReviewTime)
        if (timestamp == null) {
            _uiState.update {
                it.copy(
                    reviewScheduleInvalid = true,
                    errorMessage = "Enter a valid review date (e.g. Jan 26, 2027) and time (e.g. 09:00 AM)."
                )
            }
            return
        }
        val normalizedTag = state.tagId.trim().uppercase()
        _uiState.update { it.copy(isSaving = true, errorMessage = null, reviewScheduleInvalid = false) }

        viewModelScope.launch {
            try {
                // Tags are unique in the DB; surface a friendly error instead of a constraint crash.
                val existingWithTag = equipmentDao.getEquipmentByTag(normalizedTag)
                if (existingWithTag != null && existingWithTag.id != state.id) {
                    _uiState.update {
                        it.copy(isSaving = false, errorMessage = "Tag ID '$normalizedTag' is already registered.")
                    }
                    return@launch
                }

                val item = EquipmentItem(
                    id = state.id,
                    tagId = normalizedTag,
                    locationDescription = state.locationDescription.trim(),
                    equipmentType = state.equipmentType.trim(),
                    serialNumber = state.serialNumber.trim(),
                    installDate = state.installDate.trim().takeIf { it.isNotBlank() },
                    assignedChecklist = state.assignedChecklist.trim(),
                    reviewFrequency = state.reviewFrequency.trim(),
                    assignedReviewDate = state.assignedReviewDate.trim(),
                    assignedReviewTime = state.assignedReviewTime.trim(),
                    nextReviewTimestamp = timestamp,
                    reminderEnabled = state.reminderEnabled,
                    reminderLeadDays = state.reminderLeadDays
                )
                // Free tier allows 5 NEW asset registrations per calendar month (inspections
                // are unlimited). Editing an existing asset never consumes the quota.
                val insertedId: Long? = if (item.id == 0L && entitlementManager != null) {
                    entitlementManager.tryCreateEquipment(item, isProUser = isProUser())
                } else {
                    equipmentDao.upsertEquipment(item)
                }
                if (insertedId == null) {
                    _uiState.update {
                        it.copy(
                            isSaving = false,
                            showPaywall = true,
                            errorMessage = ASSET_QUOTA_BLOCKED_MESSAGE
                        )
                    }
                    return@launch
                }
                val savedItem = if (item.id == 0L) item.copy(id = insertedId) else item
                // clearFiredState makes a changed due date schedule cleanly without re-posting
                // a notification that already fired for the previous cycle.
                reminderManager?.clearFiredState(savedItem.id)
                reminderManager?.scheduleReminder(savedItem)

                _uiState.update { it.copy(isSaving = false, isSavedSuccess = true) }
            } catch (e: Exception) {
                _uiState.update { it.copy(isSaving = false, errorMessage = "Error saving equipment: ${e.message}") }
            }
        }
    }

    companion object {
        internal const val MUTATION_BLOCKED_MESSAGE =
            "You can't add or edit assets without a verified session. Reconnect and sign in, then try again."
        internal const val ROLE_BLOCKED_MESSAGE =
            "Your role doesn't allow adding or editing assets. Ask an account admin for access."
        internal const val ASSET_QUOTA_BLOCKED_MESSAGE =
            "Your plan allows 5 new asset registrations per month. Upgrade to Pro for unlimited asset registrations."
    }

    class Factory(
        private val equipmentId: Long?,
        private val equipmentDao: EquipmentDao,
        private val reminderManager: InspectionReminderManager? = null,
        private val canMutate: () -> Boolean,
        private val canManageAssets: () -> Boolean = { true },
        private val entitlementManager: EntitlementManager? = null,
        private val isProUser: () -> Boolean = { false }
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return EquipmentFormViewModel(
                equipmentId,
                equipmentDao,
                reminderManager,
                canMutate,
                canManageAssets,
                entitlementManager,
                isProUser
            ) as T
        }
    }
}
