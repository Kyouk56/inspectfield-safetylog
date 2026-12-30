package com.safetylog.app.ui.report

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.safetylog.app.data.auth.AuthRepository
import com.safetylog.app.data.dao.EquipmentDao
import com.safetylog.app.data.dao.InspectionDao
import com.safetylog.app.data.dao.ProfileDao
import com.safetylog.app.data.model.EquipmentItem
import com.safetylog.app.data.model.InspectionRecord
import com.safetylog.app.data.model.InspectorProfile
import com.safetylog.app.util.InspectionPdfGenerator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Calendar
import java.util.TimeZone

@Immutable
data class ReportUiState(
    val startDateMillis: Long = 0,
    val endDateMillis: Long = 0,
    val selectedPreset: ReportDatePreset = ReportDatePreset.THIS_MONTH,
    val recordsWithEquipment: List<Pair<EquipmentItem, InspectionRecord>> = emptyList(),
    val profile: InspectorProfile? = null,
    val isGeneratingPdf: Boolean = false,
    val generatedPdfFile: File? = null,
    val errorMessage: String? = null,
    val isLoadingData: Boolean = false
) {
    val totalInspections: Int get() = recordsWithEquipment.size
    val passedCount: Int get() = recordsWithEquipment.count { it.second.overallStatus.equals("PASSED", ignoreCase = true) }
    val deficientCount: Int get() = recordsWithEquipment.count { it.second.overallStatus.equals("DEFICIENT", ignoreCase = true) }
}

enum class ReportDatePreset(val displayName: String) {
    THIS_MONTH("This Month"),
    LAST_30_DAYS("Last 30 Days"),
    LAST_90_DAYS("Last 90 Days"),
    ALL_TIME("All Time")
}

class ReportViewModel(
    private val inspectionDao: InspectionDao,
    private val equipmentDao: EquipmentDao,
    private val profileDao: ProfileDao,
    private val pdfGenerator: InspectionPdfGenerator,
    private val authRepository: AuthRepository? = null
) : ViewModel() {

    private val _uiState = MutableStateFlow(ReportUiState())
    val uiState: StateFlow<ReportUiState> = _uiState.asStateFlow()

    private var loadJob: Job? = null
    private var pdfJob: Job? = null
    private var loadGeneration = 0L
    private var rangeGeneration = 0L
    private var pdfRequestId = 0L

    init {
        applyPreset(ReportDatePreset.THIS_MONTH)
        loadProfile()
    }

    private fun loadProfile() {
        viewModelScope.launch {
            val authFlow = authRepository?.currentUser ?: flowOf(null)
            combine(profileDao.getProfile(), authFlow) { prof, authUser ->
                if (prof != null && prof.inspectorName.isNotBlank()) {
                    prof
                } else if (authUser != null) {
                    InspectorProfile(
                        id = prof?.id ?: 1,
                        companyName = prof?.companyName?.takeIf { it.isNotBlank() } ?: "Safety Operations",
                        inspectorName = prof?.inspectorName?.takeIf { it.isNotBlank() } ?: authUser.displayName.ifBlank { "Certified Technician" },
                        certificationNumber = prof?.certificationNumber ?: "",
                        contactEmail = prof?.contactEmail?.takeIf { it.isNotBlank() } ?: authUser.email,
                        contactPhone = prof?.contactPhone ?: ""
                    )
                } else {
                    prof
                }
            }.collect { effectiveProfile ->
                _uiState.update { current ->
                    val profileChanged = current.profile != effectiveProfile
                    current.copy(
                        profile = effectiveProfile,
                        generatedPdfFile = if (profileChanged) null else current.generatedPdfFile
                    )
                }
            }
        }
    }

    fun applyPreset(preset: ReportDatePreset) {
        val range = rangeForPreset(preset, System.currentTimeMillis())
        // Invalidate any in-flight PDF generation and cancel it so the Generate button
        // cannot stay stuck in "generating" after a preset change.
        rangeGeneration++
        pdfRequestId++
        pdfJob?.cancel()
        pdfJob = null
        _uiState.update { stateForPreset(it, preset, range) }
        loadRecords(range.startMillis, range.endMillis)
    }

    private fun loadRecords(start: Long, end: Long) {
        // Cancel any in-flight load and tag this request so a slow older query can never
        // overwrite the results of a newer preset selection.
        loadJob?.cancel()
        val generation = ++loadGeneration
        val requestRangeGeneration = rangeGeneration
        loadJob = viewModelScope.launch {
            _uiState.update { it.copy(isLoadingData = true) }
            val records = inspectionDao.getInspectionsInRange(start, end)
            val equipmentMap = equipmentDao.getAllEquipment().associateBy { it.id }

            val pairs = records.mapNotNull { record ->
                val eq = equipmentMap[record.equipmentId]
                if (eq != null) Pair(eq, record) else null
            }

            if (generation != loadGeneration || requestRangeGeneration != rangeGeneration) return@launch
            _uiState.update {
                it.copy(
                    recordsWithEquipment = pairs,
                    isLoadingData = false
                )
            }
        }
    }

    fun generatePdf() {
        val state = _uiState.value
        if (state.recordsWithEquipment.isEmpty()) {
            _uiState.update { it.copy(errorMessage = "No inspection records found in the selected date range.") }
            return
        }

        pdfJob?.cancel()
        val generation = rangeGeneration
        val requestId = ++pdfRequestId
        val profile = state.profile
        val records = state.recordsWithEquipment
        pdfJob = viewModelScope.launch {
            _uiState.update { it.copy(isGeneratingPdf = true, errorMessage = null) }
            try {
                val pdfFile = withContext(Dispatchers.IO) {
                    pdfGenerator.generateReport(profile, records)
                }
                // Preset changed or a newer request started: discard the stale result but
                // never leave the spinner/disabled button stuck.
                if (!isPdfResultCurrent(generation, rangeGeneration, requestId, pdfRequestId)) {
                    if (requestId == pdfRequestId) {
                        _uiState.update { it.copy(isGeneratingPdf = false) }
                    }
                    return@launch
                }
                _uiState.update { it.copy(isGeneratingPdf = false, generatedPdfFile = pdfFile) }
            } catch (e: CancellationException) {
                // Cancelled by a preset change or a newer generate request: the newer owner
                // of isGeneratingPdf is responsible, except when no newer request exists.
                if (requestId == pdfRequestId) {
                    _uiState.update { it.copy(isGeneratingPdf = false) }
                }
                throw e
            } catch (e: Exception) {
                if (!isPdfResultCurrent(generation, rangeGeneration, requestId, pdfRequestId)) {
                    if (requestId == pdfRequestId) {
                        _uiState.update { it.copy(isGeneratingPdf = false) }
                    }
                    return@launch
                }
                _uiState.update { it.copy(isGeneratingPdf = false, errorMessage = "Error generating PDF: ${e.message}") }
            }
        }
    }

    fun clearError() {
        _uiState.update { it.copy(errorMessage = null) }
    }

    companion object {
        internal data class ReportRange(val startMillis: Long, val endMillis: Long)

        /** True only when both the range generation and the PDF request id are still current. */
        internal fun isPdfResultCurrent(
            generation: Long,
            currentGeneration: Long,
            requestId: Long,
            currentRequestId: Long
        ): Boolean = generation == currentGeneration && requestId == currentRequestId

        /** State transition for a preset change: clears the stale PDF and any generating flag. */
        internal fun stateForPreset(
            current: ReportUiState,
            preset: ReportDatePreset,
            range: ReportRange
        ): ReportUiState = current.copy(
            startDateMillis = range.startMillis,
            endDateMillis = range.endMillis,
            selectedPreset = preset,
            isGeneratingPdf = false,
            generatedPdfFile = null,
            errorMessage = null
        )

        /**
         * DST-safe report range per preset, computed in local calendar days (Calendar.add
         * DAY_OF_YEAR handles 23/25-hour DST days without shifting the day boundary).
         */
        internal fun rangeForPreset(
            preset: ReportDatePreset,
            nowMillis: Long,
            timeZone: TimeZone = TimeZone.getDefault()
        ): ReportRange {
            val end = nowMillis
            val start = when (preset) {
                ReportDatePreset.THIS_MONTH -> Calendar.getInstance(timeZone).apply {
                    timeInMillis = nowMillis
                    set(Calendar.DAY_OF_MONTH, 1)
                    set(Calendar.HOUR_OF_DAY, 0)
                    set(Calendar.MINUTE, 0)
                    set(Calendar.SECOND, 0)
                    set(Calendar.MILLISECOND, 0)
                }.timeInMillis
                ReportDatePreset.LAST_30_DAYS -> Calendar.getInstance(timeZone).apply {
                    timeInMillis = nowMillis
                    add(Calendar.DAY_OF_YEAR, -30)
                }.timeInMillis
                ReportDatePreset.LAST_90_DAYS -> Calendar.getInstance(timeZone).apply {
                    timeInMillis = nowMillis
                    add(Calendar.DAY_OF_YEAR, -90)
                }.timeInMillis
                ReportDatePreset.ALL_TIME -> 0L
            }
            return ReportRange(start, end)
        }
    }

    class Factory(
        private val inspectionDao: InspectionDao,
        private val equipmentDao: EquipmentDao,
        private val profileDao: ProfileDao,
        private val pdfGenerator: InspectionPdfGenerator,
        private val authRepository: AuthRepository? = null
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return ReportViewModel(inspectionDao, equipmentDao, profileDao, pdfGenerator, authRepository) as T
        }
    }
}
