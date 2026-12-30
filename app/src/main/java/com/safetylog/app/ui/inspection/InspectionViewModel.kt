package com.safetylog.app.ui.inspection

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.android.billingclient.api.BillingClient
import com.safetylog.app.data.BillingRepository
import com.safetylog.app.data.PurchaseFlowResult
import com.safetylog.app.data.auth.AuthRepository
import com.safetylog.app.data.auth.AuthorizationPolicy
import com.safetylog.app.data.auth.AuthorizationRepository
import com.safetylog.app.data.auth.PaymentStatus
import com.safetylog.app.data.auth.SubscriptionTier
import com.safetylog.app.data.auth.UserRole
import com.safetylog.app.data.dao.EquipmentDao
import com.safetylog.app.data.dao.InspectionDao
import com.safetylog.app.data.model.EquipmentItem
import com.safetylog.app.data.model.InspectionRecord
import com.safetylog.app.data.reminder.InspectionReminderManager
import com.safetylog.app.data.sync.TeamSyncEngine
import com.safetylog.app.domain.EntitlementManager
import com.safetylog.app.util.ReviewSchedule
import com.safetylog.app.util.ServerAuthorization
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch

@androidx.compose.runtime.Immutable
data class InspectionUiState(
    val equipment: EquipmentItem? = null,
    // Checks start unverified: a fresh audit must never be pre-certified as PASSED, so the
    // inspector has to confirm each check (or use "Pass All") before it counts.
    val isPressureOk: Boolean = false,
    val isHoseIntact: Boolean = false,
    val isPinSealed: Boolean = false,
    val isSignagePresent: Boolean = false,
    val isAccessUnobstructed: Boolean = false,
    val notes: String = "",
    val photoUri: String? = null,
    val signaturePath: String? = null,
    val isSaving: Boolean = false,
    val showPaywall: Boolean = false,
    val errorMessage: String? = null,
    val isSavedSuccess: Boolean = false,
    // Async post-save webhook dispatch / cloud backup status (additive; save never blocks on them).
    val syncDispatchPending: Boolean = false,
    val syncDispatchError: String? = null,
    val pendingWebhookDispatches: Int = 0,
    val backupPending: Boolean = false,
    val backupError: String? = null,
    // Release Play purchase launched from the quota paywall: once the verified entitlement
    // lands the inspection saves automatically (and this note disappears).
    val upgradePending: Boolean = false,
    val isAdFree: Boolean = false,
    val subscriptionTier: SubscriptionTier = SubscriptionTier.FREE,
    val effectiveTier: SubscriptionTier = SubscriptionTier.FREE,
    val paymentStatus: PaymentStatus = PaymentStatus.ACTIVE,
    val userRole: UserRole = UserRole.USER,
    val enterpriseSeats: Int = 1
) {
    val overallStatus: String
        get() = if (isPressureOk && isHoseIntact && isPinSealed && isSignagePresent && isAccessUnobstructed) {
            "PASSED"
        } else {
            "DEFICIENT"
        }

    val isAllChecksPassed: Boolean
        get() = overallStatus == "PASSED"

    /**
     * Compliance gate evaluated before persisting. Anything short of every check explicitly
     * passed is a DEFICIENT record, which requires observed remarks; the technician signature
     * is always mandatory.
     */
    fun saveCheck(signaturePath: String?): InspectionSaveCheck = when {
        !isAllChecksPassed && notes.isBlank() ->
            InspectionSaveCheck.Blocked("Deficiency detected: observations/remarks are required for audit compliance.")
        signaturePath.isNullOrBlank() ->
            InspectionSaveCheck.Blocked("Please capture and confirm technician signature before saving.")
        else -> InspectionSaveCheck.Ready(signaturePath)
    }
}

/** Outcome of [InspectionUiState.saveCheck]: either a blocking message or a confirmed signature. */
sealed interface InspectionSaveCheck {
    data class Blocked(val message: String) : InspectionSaveCheck
    data class Ready(val signaturePath: String) : InspectionSaveCheck
}

class InspectionViewModel(
    private val equipmentId: Long,
    private val equipmentDao: EquipmentDao,
    private val inspectionDao: InspectionDao,
    private val entitlementManager: EntitlementManager,
    private val billingRepository: BillingRepository,
    private val authRepository: AuthRepository,
    private val authorizationRepository: AuthorizationRepository,
    private val teamSyncEngine: TeamSyncEngine? = null,
    private val reminderManager: InspectionReminderManager? = null,
    // Application-owned scope for post-save webhook/backup work; must outlive this ViewModel
    // because the form auto-navigates away (cancelling viewModelScope) right after save.
    private val postSaveScope: CoroutineScope? = null
) : ViewModel() {

    private val effectivePostSaveScope: CoroutineScope get() = postSaveScope ?: viewModelScope

    private val _uiState = MutableStateFlow(InspectionUiState())
    val uiState: StateFlow<InspectionUiState> = _uiState.asStateFlow()

    // The paywall sheet calls onDismissRequest immediately after a successful launch; this
    // one-shot flag tells dismissPaywall() that dismissal is not the user cancelling.
    private var justLaunchedBilling = false
    // True only when the user hit the quota wall in saveInspection(): a Pro purchase from
    // that flow resumes the save. Opening the paywall from an ad banner never arms this.
    private var quotaBlockedSaveRequested = false
    // Sequence of the last BillingRepository purchase-flow event observed when arming, so
    // stale cancel/error events from before the purchase cannot clear the pending flag.
    private var upgradeArmedSequence = 0L
    // Invalidates a previous pending-upgrade timeout when a new attempt starts or is cleared.
    private var upgradePendingToken = 0

    init {
        loadEquipment()
        // The paywall's role gating reads userRole: the signed snapshot wins while it is
        // within the bounded offline grace, otherwise the signed-in user's role, defaulting
        // to USER. A session the server rejected is USER (nothing local is trusted).
        viewModelScope.launch {
            combine(
                authRepository.currentUser,
                authorizationRepository.snapshot,
                authorizationRepository.sessionRejected,
                AuthorizationPolicy.graceTickFlowWhenActive(authorizationRepository.snapshot)
            ) { user, signed, sessionRejected, nowEpochSeconds ->
                AuthorizationPolicy.resolveReadOnlyRole(
                    serverConfigured = ServerAuthorization.isConfigured,
                    snapshot = signed,
                    localRole = user?.role,
                    nowEpochSeconds = nowEpochSeconds,
                    sessionRejected = sessionRejected
                )
            }.collect { role ->
                _uiState.update { it.copy(userRole = role) }
            }
        }
        // Ad-free gating trusts a cached signed snapshot when the server is configured
        // (so a server-provisioned tier hides ads without a local Play purchase) while it
        // is within the bounded offline grace, never hiding a local paid grant; a rejected
        // session grants nothing local.
        viewModelScope.launch {
            combine(
                billingRepository.isAdFree,
                authorizationRepository.snapshot,
                authorizationRepository.sessionRejected,
                AuthorizationPolicy.graceTickFlowWhenActive(authorizationRepository.snapshot)
            ) { localAdFree, signed, sessionRejected, nowEpochSeconds ->
                AuthorizationPolicy.resolveEffectiveAdFree(
                    serverConfigured = ServerAuthorization.isConfigured,
                    snapshot = signed,
                    localAdFree = localAdFree,
                    nowEpochSeconds = nowEpochSeconds,
                    sessionRejected = sessionRejected
                )
            }.collect { adFree ->
                _uiState.update { it.copy(isAdFree = adFree) }
            }
        }
        // Paywall tier / payment status use the same snapshot + bounded offline grace +
        // rejected-session rule as the Dashboard (AuthorizationPolicy.paywallTierStatus).
        viewModelScope.launch {
            combine(
                combine(
                    billingRepository.currentTier,
                    billingRepository.effectiveTier,
                    billingRepository.paymentStatus
                ) { tier, effective, status -> Triple(tier, effective, status) },
                authorizationRepository.snapshot,
                authorizationRepository.sessionRejected,
                AuthorizationPolicy.graceTickFlowWhenActive(authorizationRepository.snapshot)
            ) { local, signed, sessionRejected, nowEpochSeconds ->
                AuthorizationPolicy.paywallTierStatus(
                    serverConfigured = ServerAuthorization.isConfigured,
                    snapshot = signed,
                    sessionRejected = sessionRejected,
                    localTier = local.first,
                    localEffectiveTier = local.second,
                    localPaymentStatus = local.third,
                    nowEpochSeconds = nowEpochSeconds
                )
            }.collect { status ->
                _uiState.update {
                    it.copy(
                        subscriptionTier = status.tier,
                        effectiveTier = status.effectiveTier,
                        paymentStatus = status.paymentStatus
                    )
                }
            }
        }
        viewModelScope.launch {
            billingRepository.enterpriseSeats.collect { seats ->
                _uiState.update { it.copy(enterpriseSeats = seats) }
            }
        }
        // Release purchase resume: the Play confirmation/verification arrives asynchronously
        // after the sheet closed, so when the authoritative Pro entitlement becomes active
        // while an upgrade is pending, resume the save once instead of silently dropping it.
        viewModelScope.launch {
            combine(
                billingRepository.isProUser,
                authorizationRepository.snapshot,
                authorizationRepository.sessionRejected,
                AuthorizationPolicy.graceTickFlowWhenActive(authorizationRepository.snapshot)
            ) { localIsPro, signed, sessionRejected, nowEpochSeconds ->
                AuthorizationPolicy.isProEntitlement(
                    serverConfigured = ServerAuthorization.isConfigured,
                    snapshot = signed,
                    localIsPro = localIsPro,
                    nowEpochSeconds = nowEpochSeconds,
                    sessionRejected = sessionRejected
                )
            }.collect { isPro ->
                val state = _uiState.value
                if (shouldResumePendingSave(state.upgradePending, isPro)) {
                    quotaBlockedSaveRequested = false
                    upgradePendingToken++
                    _uiState.update { it.copy(upgradePending = false, showPaywall = false) }
                    if (!state.isSavedSuccess && !state.isSaving) {
                        saveInspection()
                    }
                }
            }
        }
        // Clear the pending-upgrade save when Play reports a cancelled/failed purchase or the
        // authorization server rejects the purchase verification (bounded timeout also clears).
        viewModelScope.launch {
            billingRepository.purchaseFlowResult.collect { event ->
                val state = _uiState.value
                if (state.upgradePending && shouldClearPendingUpgrade(event, upgradeArmedSequence)) {
                    quotaBlockedSaveRequested = false
                    upgradePendingToken++
                    _uiState.update {
                        it.copy(
                            upgradePending = false,
                            errorMessage = if (event?.isVerificationRejected == true) {
                                "Purchase could not be verified; the upgrade was not applied."
                            } else {
                                it.errorMessage
                            }
                        )
                    }
                }
            }
        }
    }

    /** Clears a pending release upgrade note without saving (explicit banner Dismiss). */
    fun clearUpgradePending() {
        quotaBlockedSaveRequested = false
        upgradePendingToken++
        _uiState.update { it.copy(upgradePending = false) }
    }

    private fun scheduleUpgradeTimeout(token: Int) {
        viewModelScope.launch {
            delay(UPGRADE_PENDING_TIMEOUT_MS)
            if (shouldClearPendingOnTimeout(token, upgradePendingToken, _uiState.value.upgradePending)) {
                quotaBlockedSaveRequested = false
                _uiState.update { it.copy(upgradePending = false) }
            }
        }
    }

    private fun loadEquipment() {
        viewModelScope.launch {
            val item = equipmentDao.getEquipmentById(equipmentId)
            _uiState.update { it.copy(equipment = item) }
        }
    }

    fun onPressureChanged(ok: Boolean) {
        _uiState.update { it.copy(isPressureOk = ok) }
    }

    fun onHoseChanged(ok: Boolean) {
        _uiState.update { it.copy(isHoseIntact = ok) }
    }

    fun onPinChanged(ok: Boolean) {
        _uiState.update { it.copy(isPinSealed = ok) }
    }

    fun onSignageChanged(ok: Boolean) {
        _uiState.update { it.copy(isSignagePresent = ok) }
    }

    fun onAccessChanged(ok: Boolean) {
        _uiState.update { it.copy(isAccessUnobstructed = ok) }
    }

    fun setAllChecksPassed() {
        _uiState.update {
            it.copy(
                isPressureOk = true,
                isHoseIntact = true,
                isPinSealed = true,
                isSignagePresent = true,
                isAccessUnobstructed = true,
                errorMessage = null
            )
        }
    }

    fun onNotesChanged(notes: String) {
        _uiState.update { it.copy(notes = notes, errorMessage = null) }
    }

    fun onPhotoSelected(uri: String?) {
        _uiState.update { it.copy(photoUri = uri) }
    }

    fun onPhotoSelectionFailed(message: String = "Failed to attach defect photo. Please try again.") {
        _uiState.update { it.copy(errorMessage = message) }
    }

    fun onSignatureCaptured(path: String) {
        _uiState.update { it.copy(signaturePath = path, errorMessage = null) }
    }

    fun openPaywall() {
        _uiState.update { it.copy(showPaywall = true) }
    }

    fun dismissPaywall() {
        // Dismissal right after a successful launch keeps the pending-upgrade save; a later
        // user dismissal (opening and closing the sheet without buying) clears it.
        val keepPending = justLaunchedBilling
        justLaunchedBilling = false
        val nextPending = pendingAfterDismiss(justLaunched = keepPending, currentPending = _uiState.value.upgradePending)
        if (!nextPending) {
            quotaBlockedSaveRequested = false
            upgradePendingToken++
        }
        _uiState.update {
            it.copy(showPaywall = false, upgradePending = nextPending)
        }
    }

    fun clearError() {
        _uiState.update { it.copy(errorMessage = null) }
    }

    /** Next due date + timestamp honouring the asset's configured review time of day. */
    private fun calculateNextReviewForAsset(equipment: EquipmentItem): Pair<String, Long> =
        ReviewSchedule.nextReviewForAsset(
            frequency = equipment.reviewFrequency,
            assignedReviewTime = equipment.assignedReviewTime
        )

    fun saveInspection(forcedSignaturePath: String? = null) {
        val currentState = _uiState.value
        // Double-tap guard: reject a second save while one is already in flight.
        if (!shouldStartSave(currentState.isSaving)) return
        // Do not clear upgradePending here: a validation or quota block must keep it so a
        // future Pro grant still auto-resumes; it clears only on a successful insert or when
        // Pro is already active at entry.
        val sigPath = forcedSignaturePath ?: currentState.signaturePath

        val signaturePath = when (val check = currentState.saveCheck(sigPath)) {
            is InspectionSaveCheck.Blocked -> {
                _uiState.update { it.copy(errorMessage = check.message) }
                return
            }
            is InspectionSaveCheck.Ready -> check.signaturePath
        }

        // Set isSaving synchronously BEFORE launching so a rapid second tap is rejected even
        // before the coroutine starts running.
        _uiState.update { it.copy(isSaving = true) }

        viewModelScope.launch {
            try {
                // The cached signed snapshot is authoritative when a server is configured
                // and still within the bounded offline grace (matching the dashboard);
                // local billing state is the fallback once the grace expires or with no
                // snapshot, and a rejected server session trusts nothing local.
                val snapshot = authorizationRepository.snapshot.value
                val sessionRejected = authorizationRepository.sessionRejected.value
                val isPro = AuthorizationPolicy.isProEntitlement(
                    serverConfigured = ServerAuthorization.isConfigured,
                    snapshot = snapshot,
                    localIsPro = billingRepository.isProUser.value,
                    sessionRejected = sessionRejected
                )
                if (shouldClearPendingUpgradeOnSave(isPro, _uiState.value.upgradePending)) {
                    quotaBlockedSaveRequested = false
                    upgradePendingToken++
                    _uiState.update { it.copy(upgradePending = false) }
                }

                val currentEq = currentState.equipment
                val protocol = if (!currentEq?.assignedChecklist.isNullOrBlank()) {
                    com.safetylog.app.domain.ChecklistRegistry.getChecklistByName(currentEq.assignedChecklist)
                } else {
                    com.safetylog.app.domain.ChecklistRegistry.getChecklistForType(currentEq?.equipmentType ?: "")
                }

                val record = InspectionRecord(
                    equipmentId = equipmentId,
                    timestamp = System.currentTimeMillis(),
                    isPressureOk = currentState.isPressureOk,
                    isHoseIntact = currentState.isHoseIntact,
                    isPinSealed = currentState.isPinSealed,
                    isSignagePresent = currentState.isSignagePresent,
                    isAccessUnobstructed = currentState.isAccessUnobstructed,
                    overallStatus = currentState.overallStatus,
                    notes = currentState.notes.takeIf { it.isNotBlank() },
                    photoUri = currentState.photoUri,
                    signaturePath = signaturePath,
                    checklistName = protocol.categoryName,
                    checklistSummary = if (currentState.isAllChecksPassed) {
                        "${listOf(currentState.isPressureOk, currentState.isHoseIntact, currentState.isPinSealed, currentState.isSignagePresent, currentState.isAccessUnobstructed).count { it }}/5 ${protocol.categoryName} checks verified passed"
                    } else {
                        "Deficiencies recorded during ${protocol.categoryName} inspection"
                    }
                )

                // D-11: quota is enforced atomically with the insert.
                val insertedId = entitlementManager.tryCreateInspection(record, isPro)
                if (insertedId == null) {
                    // Only a genuine quota-blocked save request arms the release
                    // pending-upgrade resume (ad-banner paywall opens never do).
                    quotaBlockedSaveRequested = true
                    _uiState.update { it.copy(isSaving = false, showPaywall = true) }
                    return@launch
                }

                // Automatically advance asset's next review date according to assigned frequency
                if (currentEq != null) {
                    val (nextDate, nextTimestamp) = calculateNextReviewForAsset(currentEq)
                    val updatedEquipment = currentEq.copy(
                        assignedReviewDate = nextDate,
                        nextReviewTimestamp = nextTimestamp
                    )
                    equipmentDao.updateEquipment(updatedEquipment)
                    reminderManager?.scheduleReminder(updatedEquipment)
                }

                // Save result is committed immediately; webhook dispatch and cloud backup run
                // asynchronously afterwards and never block the UI (failures are queued in the
                // bounded retry outbox / surfaced via additive state fields).
                quotaBlockedSaveRequested = false
                upgradePendingToken++
                _uiState.update { it.copy(isSaving = false, isSavedSuccess = true, upgradePending = false) }

                val savedRecord = record.copy(id = insertedId)
                launchPostSaveSync(
                    savedRecord = savedRecord,
                    equipment = currentEq,
                    snapshot = snapshot,
                    sessionRejected = sessionRejected
                )
            } catch (e: Exception) {
                _uiState.update { it.copy(isSaving = false, errorMessage = "Error saving inspection: ${e.message}") }
            }
        }
    }

    /**
     * Fire-and-forget post-save sync: retries queued dispatches, sends the new inspection
     * through the deduped outbox, then backs up to the cloud folder. Runs on its own
     * coroutine so the inspection save completes without waiting on network I/O.
     */
    private fun launchPostSaveSync(
        savedRecord: InspectionRecord,
        equipment: EquipmentItem?,
        snapshot: com.safetylog.app.data.auth.AuthorizationSnapshot?,
        sessionRejected: Boolean
    ) {
        val canDispatch = AuthorizationPolicy.allowsSharingEntitlement(
            serverConfigured = ServerAuthorization.isConfigured,
            snapshot = snapshot,
            localAllowsSharing = billingRepository.canShareBetweenAccounts.value,
            sessionRejected = sessionRejected
        )
        if (!canDispatch) return
        val engine = teamSyncEngine ?: return
        val companyConfig = billingRepository.companyOAuthConfig.value
        // Runs on the application scope (not viewModelScope) so auto-navigation popping the
        // form cannot cancel an in-flight webhook/backup request.
        val scope = effectivePostSaveScope
        if (companyConfig.webhookAutoDispatch && companyConfig.webhookUrl.isNotBlank()) {
            com.safetylog.app.util.PostSaveSync.launch(
                scope = scope,
                onSuccess = {
                    _uiState.update {
                        it.copy(
                            syncDispatchPending = false,
                            syncDispatchError = null,
                            pendingWebhookDispatches = engine.pendingOutboxCount()
                        )
                    }
                },
                onFailure = { msg ->
                    _uiState.update {
                        it.copy(
                            syncDispatchPending = false,
                            syncDispatchError = msg ?: "Webhook dispatch failed; queued for retry.",
                            pendingWebhookDispatches = engine.pendingOutboxCount()
                        )
                    }
                }
            ) {
                _uiState.update {
                    it.copy(syncDispatchPending = true, syncDispatchError = null, pendingWebhookDispatches = engine.pendingOutboxCount())
                }
                try {
                    // Retry previously queued failures first (bounded; still-failing stay queued).
                    engine.retryOutboxDispatches(companyConfig)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Exception) {}
                engine.dispatchInspectionWithOutbox(savedRecord, equipment, companyConfig)
            }
        }
        if (companyConfig.cloudDriveAutoBackup && companyConfig.cloudDriveFolderUri.isNotBlank()) {
            com.safetylog.app.util.PostSaveSync.launch(
                scope = scope,
                onSuccess = {
                    _uiState.update { it.copy(backupPending = false, backupError = null) }
                },
                onFailure = { msg ->
                    _uiState.update {
                        it.copy(
                            backupPending = false,
                            backupError = msg ?: "Cloud backup failed; it will retry automatically."
                        )
                    }
                }
            ) {
                _uiState.update { it.copy(backupPending = true, backupError = null) }
                engine.backupToCloudDriveFolderWithOutbox(companyConfig.cloudDriveFolderUri)
            }
        }
    }

    /**
     * Records the tier selected in the paywall. This must NOT save the inspection:
     * [upgradeToProAndSave] is the single save path invoked by the paywall's confirm
     * action. Saving here as well inserted duplicate inspection records.
     */
    fun setSubscriptionTier(tier: com.safetylog.app.data.auth.SubscriptionTier, seats: Int = 5) {
        billingRepository.setTier(tier)
        if (tier == com.safetylog.app.data.auth.SubscriptionTier.ENTERPRISE) {
            billingRepository.setEnterpriseSeats(seats)
        }
        // Do not dismiss here: the paywall closes itself only after a successful launch,
        // so a failed Play launch keeps the sheet open with its error toast.
    }

    fun upgradeToProAndSave() {
        // In release builds entitlements are granted by Play Billing callbacks, not
        // by this synchronous path. Only opt-in test builds grant + save here.
        if (com.safetylog.app.util.TestControls.isEnabled) {
            // Preserve a paid tier already applied by the paywall selection (Enterprise /
            // Ad-Free / Pro) instead of clobbering it with Pro.
            if (shouldPromoteToProOnTestUpgrade(
                    billingRepository.currentTier.value,
                    billingRepository.effectiveTier.value
                )
            ) {
                billingRepository.setProStatus(true)
            }
            _uiState.update { it.copy(showPaywall = false) }
            saveInspection()
        } else {
            _uiState.update { it.copy(showPaywall = false) }
        }
    }

    /** Returns false when Play billing could not launch; the paywall stays open with an error. */
    fun launchBillingFlow(activity: android.app.Activity, tier: com.safetylog.app.data.auth.SubscriptionTier = com.safetylog.app.data.auth.SubscriptionTier.INDIVIDUAL_PRO, seats: Int = 1): Boolean {
        if (!launchesPlayBillingFlow(tier)) {
            // Standard Free is a downgrade/close path, not a Play checkout. Applying it
            // locally is only safe in test builds or when no live recurring subscription
            // exists; a release subscriber must cancel in Google Play instead.
            if (billingRepository.hasLiveRecurringSubscription) {
                com.safetylog.app.ui.components.openPlaySubscriptions(activity)
                android.widget.Toast.makeText(
                    activity,
                    com.safetylog.app.ui.components.SUBSCRIPTION_MANAGED_BY_PLAY_TOAST,
                    android.widget.Toast.LENGTH_LONG
                ).show()
            } else {
                billingRepository.setTier(SubscriptionTier.FREE)
            }
            _uiState.update { it.copy(showPaywall = false) }
            return true
        }
        val success = billingRepository.launchBillingFlow(activity, tier, seats)
        if (success) {
            val isRelease = !com.safetylog.app.util.TestControls.isEnabled
            if (shouldArmPendingUpgrade(
                    releaseBuild = isRelease,
                    quotaBlockedSaveRequested = quotaBlockedSaveRequested,
                    tier = tier
                )
            ) {
                // Release: Play grants the entitlement asynchronously. Only a quota-blocked
                // save request for a Pro-type tier arms the pending resume (never Ad-Free or
                // an ad-banner paywall launch). Arm after the launch so the current event is
                // not mistaken for a cancellation.
                justLaunchedBilling = true
                upgradeArmedSequence = billingRepository.purchaseFlowResult.value?.sequence ?: 0L
                val token = ++upgradePendingToken
                _uiState.update { it.copy(showPaywall = false, upgradePending = true) }
                scheduleUpgradeTimeout(token)
            } else {
                // Any other successful launch (Ad-Free, ad-banner Pro) or a test build: no
                // quota-blocked save is waiting, so clear the request flag too.
                quotaBlockedSaveRequested = false
                _uiState.update { it.copy(showPaywall = false) }
            }
        } else {
            // Do not save here: the paywall's onUpgradeClicked is the single post-confirm
            // save path. Saving in both places inserted duplicate inspection records.
            _uiState.update { it.copy(errorMessage = "Billing is unavailable. Please try again later.") }
        }
        // Debug builds treat the local simulation fallback (which applies the tier) as success.
        return success || com.safetylog.app.util.TestControls.isEnabled
    }

    fun cancelSubscription() {
        billingRepository.cancelSubscription()
    }

    fun reactivateSubscription() {
        billingRepository.reactivateSubscription()
    }

    fun simulatePaymentFailed() {
        billingRepository.markPaymentFailed()
    }

    fun simulatePaymentSuccess() {
        billingRepository.reactivateSubscription()
    }

    class Factory(
        private val equipmentId: Long,
        private val equipmentDao: EquipmentDao,
        private val inspectionDao: InspectionDao,
        private val entitlementManager: EntitlementManager,
        private val billingRepository: BillingRepository,
        private val authRepository: AuthRepository,
        private val authorizationRepository: AuthorizationRepository,
        private val teamSyncEngine: TeamSyncEngine? = null,
        private val reminderManager: InspectionReminderManager? = null,
        private val postSaveScope: CoroutineScope? = null
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return InspectionViewModel(
                equipmentId = equipmentId,
                equipmentDao = equipmentDao,
                inspectionDao = inspectionDao,
                entitlementManager = entitlementManager,
                billingRepository = billingRepository,
                authRepository = authRepository,
                authorizationRepository = authorizationRepository,
                teamSyncEngine = teamSyncEngine,
                reminderManager = reminderManager,
                postSaveScope = postSaveScope
            ) as T
        }
    }

    companion object {
        /** Standard Free has no Play product to buy; it is only a downgrade/close path. */
        internal fun launchesPlayBillingFlow(tier: SubscriptionTier): Boolean =
            tier != SubscriptionTier.FREE

        /** Pure double-tap guard used by [saveInspection]. */
        internal fun shouldStartSave(isSaving: Boolean): Boolean = !isSaving

        /**
         * Test-build post-confirm upgrade only promotes to Pro when the paywall selection
         * did not already apply a paid tier (Enterprise / Ad-Free / Pro).
         */
        internal fun shouldPromoteToProOnTestUpgrade(
            currentTier: SubscriptionTier,
            effectiveTier: SubscriptionTier
        ): Boolean = currentTier == SubscriptionTier.FREE && effectiveTier == SubscriptionTier.FREE

        /** Release resume policy: save once a pending upgrade becomes Pro-entitled. */
        internal fun shouldResumePendingSave(upgradePending: Boolean, isProEntitled: Boolean): Boolean =
            upgradePending && isProEntitled

        /** At save entry, only a Pro entitlement clears a pending upgrade (validation/quota blocks keep it). */
        internal fun shouldClearPendingUpgradeOnSave(isProEntitlement: Boolean, upgradePending: Boolean): Boolean =
            isProEntitlement && upgradePending

        /** The bounded pending-upgrade timeout clears only the attempt that armed it. */
        internal fun shouldClearPendingOnTimeout(token: Int, currentToken: Int, upgradePending: Boolean): Boolean =
            token == currentToken && upgradePending

        /** Pending flag after a paywall dismissal (launch dismissal keeps it, user dismissal clears it). */
        internal fun pendingAfterDismiss(justLaunched: Boolean, currentPending: Boolean): Boolean =
            if (justLaunched) currentPending else false

        /** Bounded wait for Play verification before a pending-upgrade note/timeout clears. */
        const val UPGRADE_PENDING_TIMEOUT_MS = 120_000L

        /**
         * Arms the release pending-upgrade save ONLY when the paywall came from a save that
         * hit the free quota AND the launched tier is Pro-type (AD_FREE never arms).
         */
        internal fun shouldArmPendingUpgrade(
            releaseBuild: Boolean,
            quotaBlockedSaveRequested: Boolean,
            tier: SubscriptionTier
        ): Boolean = releaseBuild && quotaBlockedSaveRequested && AuthorizationPolicy.isProTier(tier)

        /**
         * Clears a pending upgrade when Play cancels/fails the purchase or the server
         * rejects verification (events older than the arming sequence are ignored).
         */
        internal fun shouldClearPendingUpgrade(
            event: PurchaseFlowResult?,
            armedSequence: Long
        ): Boolean {
            if (event == null) return false
            if (event.sequence <= armedSequence) return false
            return event.isUserCancelled || event.isVerificationRejected ||
                event.code != BillingClient.BillingResponseCode.OK
        }
    }
}
