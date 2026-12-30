package com.safetylog.app.ui.dashboard

import android.app.Activity
import android.content.Intent
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.safetylog.app.data.BillingRepository
import com.safetylog.app.data.auth.ApiResult
import com.safetylog.app.data.auth.AuthRepository
import com.safetylog.app.data.auth.AuthorizationPolicy
import com.safetylog.app.data.auth.CompanyOAuthConfig
import com.safetylog.app.data.auth.PaymentStatus
import com.safetylog.app.data.auth.SubscriptionTier
import com.safetylog.app.data.auth.TeamMember
import com.safetylog.app.data.auth.UserRole
import com.safetylog.app.data.dao.EquipmentDao
import com.safetylog.app.data.dao.EquipmentWithLatestInspection
import com.safetylog.app.data.dao.InspectionDao
import com.safetylog.app.data.model.EquipmentItem
import com.safetylog.app.data.reminder.InspectionReminderManager
import com.safetylog.app.data.sync.TeamSyncEngine
import com.safetylog.app.domain.EntitlementManager
import com.safetylog.app.util.ServerAuthorization
import com.safetylog.app.util.TestControls
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.*

enum class FilterStatus {
    ALL, PASSED, DEFICIENT, DUE
}

@Immutable
data class DashboardUiState(
    val equipmentList: List<EquipmentWithLatestInspection> = emptyList(),
    val searchQuery: String = "",
    val activeFilter: FilterStatus = FilterStatus.ALL,
    val isProUser: Boolean = false,
    val subscriptionTier: SubscriptionTier = SubscriptionTier.FREE,
    val effectiveTier: SubscriptionTier = SubscriptionTier.FREE,
    val paymentStatus: PaymentStatus = PaymentStatus.ACTIVE,
    val isAdFree: Boolean = false,
    val canShareBetweenAccounts: Boolean = false,
    val canUseCompanyOAuth: Boolean = false,
    val companyOAuthConfig: CompanyOAuthConfig = CompanyOAuthConfig(),
    val enterpriseSeats: Int = 5,
    val teamMembers: List<TeamMember> = emptyList(),
    val userRole: UserRole = UserRole.USER,
    val authoritativeRole: UserRole = UserRole.USER,
    val isAdminTestViewActive: Boolean = false,
    val authUser: com.safetylog.app.data.auth.AuthUser? = null,
    val assetRegistrationsThisMonth: Int = 0,
    val freeLimit: Int = 5,
    val isOnline: Boolean = true,
    val isLoading: Boolean = true,
    // Server rejected the cached session (repeated 401s): premium entitlements, sharing
    // and elevated roles stay locked until the user signs in again.
    val sessionRejected: Boolean = false,
    // Same gate as DashboardViewModel.canMutate(): false when privileged mutations are
    // fail-closed (no fresh signed snapshot, offline, or rejected session). Screens use
    // this to disable/explain billing and decommission actions instead of silently no-oping.
    val canMutateNow: Boolean = false,
    /** Clock snapshot used for due-status calculations; refreshed by a minute ticker. */
    val nowMillis: Long = System.currentTimeMillis()
) {
    // Counts and the filtered list are computed once per state instance instead of on every
    // recomposition/read. Being body initializers (not custom getters) keeps `copy()` correct.
    val totalCount: Int = equipmentList.size
    val passedCount: Int = equipmentList.count { it.lastInspectionStatus.equals("PASSED", ignoreCase = true) }
    val deficientCount: Int = equipmentList.count { it.lastInspectionStatus.equals("DEFICIENT", ignoreCase = true) }
    val dueCount: Int = equipmentList.count { item ->
        item.lastInspectionDate == null || (item.equipment.nextReviewTimestamp in 1..nowMillis)
    }

    val isSubscriptionDelinquentOrCancelled: Boolean =
        subscriptionTier != SubscriptionTier.FREE &&
                subscriptionTier != SubscriptionTier.AD_FREE &&
                !paymentStatus.isGoodStanding

    val filteredList: List<EquipmentWithLatestInspection> = run {
        val now = nowMillis
        equipmentList.filter { item ->
            val matchesSearch = searchQuery.isBlank() ||
                item.equipment.tagId.contains(searchQuery, ignoreCase = true) ||
                item.equipment.locationDescription.contains(searchQuery, ignoreCase = true) ||
                item.equipment.equipmentType.contains(searchQuery, ignoreCase = true)

            val matchesFilter = when (activeFilter) {
                FilterStatus.ALL -> true
                FilterStatus.PASSED -> item.lastInspectionStatus.equals("PASSED", ignoreCase = true)
                FilterStatus.DEFICIENT -> item.lastInspectionStatus.equals("DEFICIENT", ignoreCase = true)
                FilterStatus.DUE -> item.lastInspectionDate == null || (item.equipment.nextReviewTimestamp in 1..now)
            }
            matchesSearch && matchesFilter
        }
    }

    val monthlyProgressFraction: Float =
        if (AuthorizationPolicy.isProTier(effectiveTier)) {
            1f
        } else {
            // Free and Ad-Free both enforce the 5 new-asset monthly quota.
            (assetRegistrationsThisMonth.toFloat() / freeLimit.toFloat()).coerceIn(0f, 1f)
        }
}

private data class EquipmentCoreState(
    val summaries: List<EquipmentWithLatestInspection>,
    val query: String,
    val filter: FilterStatus
)

private data class SubscriptionState(
    val tier: SubscriptionTier,
    val effective: SubscriptionTier,
    val payStatus: PaymentStatus
)

private data class TeamState(
    val seats: Int,
    val companyConfig: CompanyOAuthConfig,
    val countThisMonth: Int,
    val members: List<TeamMember>
)

private data class EntitlementState(
    val subscription: SubscriptionState,
    val team: TeamState
)

private data class AuthState(
    val authUser: com.safetylog.app.data.auth.AuthUser?,
    val isTestView: Boolean,
    val online: Boolean,
    val assigned: UserRole,
    val roleOverride: UserRole?
)

private data class SnapshotState(
    val signed: com.safetylog.app.data.auth.AuthorizationSnapshot?,
    val sessionRejected: Boolean,
    val nowEpochSeconds: Long
)

class DashboardViewModel(
    private val equipmentDao: EquipmentDao,
    private val inspectionDao: InspectionDao,
    private val entitlementManager: EntitlementManager,
    private val billingRepository: BillingRepository,
    private val authRepository: AuthRepository,
    private val authorizationRepository: com.safetylog.app.data.auth.AuthorizationRepository,
    private val teamSyncEngine: TeamSyncEngine? = null,
    private val reminderManager: InspectionReminderManager? = null,
    private val networkMonitor: com.safetylog.app.util.NetworkMonitor? = null,
    private val mediaCleanup: com.safetylog.app.data.InspectionMediaCleanup? = null
) : ViewModel() {

    private val _searchQuery = MutableStateFlow("")
    private val _activeFilter = MutableStateFlow(FilterStatus.ALL)
    private val _isAdminTestViewActive = MutableStateFlow(false)
    private val _userRoleOverride = MutableStateFlow<UserRole?>(null)

    private val equipmentCoreFlow: Flow<EquipmentCoreState> = combine(
        equipmentDao.getEquipmentSummaries(),
        _searchQuery,
        _activeFilter
    ) { summaries, query, filter ->
        EquipmentCoreState(summaries, query, filter)
    }

    private val entitlementFlow: Flow<EntitlementState> = combine(
        combine(
            billingRepository.currentTier,
            billingRepository.effectiveTier,
            billingRepository.paymentStatus
        ) { tier, effective, payStatus ->
            SubscriptionState(tier, effective, payStatus)
        },
        combine(
            billingRepository.enterpriseSeats,
            billingRepository.companyOAuthConfig,
            entitlementManager.countAssetRegistrationsThisMonthFlow(),
            billingRepository.teamMembers
        ) { seats, companyConfig, countThisMonth, members ->
            TeamState(seats, companyConfig, countThisMonth, members)
        }
    ) { subscription, team ->
        EntitlementState(subscription, team)
    }

    private val authStateFlow: Flow<AuthState> = combine(
        authRepository.currentUser,
        _isAdminTestViewActive,
        networkMonitor?.isOnline ?: MutableStateFlow(true),
        authRepository.assignedRole,
        _userRoleOverride
    ) { authUser, isTestView, online, assigned, roleOverride ->
        AuthState(authUser, isTestView, online, assigned, roleOverride)
    }

    // Snapshot + rejection + the shared grace ticker: the tick re-evaluates the bounded
    // offline-grace boundary even when no other observable state changes, so a snapshot
    // stops being authoritative as soon as its grace expires (not only on the next event).
    // Ticking is gated on a snapshot existing: with none there is no grace to expire.
    private val snapshotStateFlow: Flow<SnapshotState> = combine(
        authorizationRepository.snapshot,
        authorizationRepository.sessionRejected,
        AuthorizationPolicy.graceTickFlowWhenActive(authorizationRepository.snapshot)
    ) { signed, sessionRejected, nowEpochSeconds ->
        SnapshotState(signed, sessionRejected, nowEpochSeconds)
    }

    // Minute ticker so OVERDUE/due counts update live while the dashboard is open even when
    // no equipment or inspection rows change. Tied to the stateIn WhileSubscribed lifecycle.
    private val clockFlow: Flow<Long> = flow {
        while (true) {
            emit(System.currentTimeMillis())
            kotlinx.coroutines.delay(60_000L)
        }
    }

    val uiState: StateFlow<DashboardUiState> = combine(
        equipmentCoreFlow,
        entitlementFlow,
        authStateFlow,
        snapshotStateFlow,
        clockFlow
    ) { core, entitlement, auth, snapshotState, nowMillis ->
        val signed = snapshotState.signed
        val sessionRejectedRaw = snapshotState.sessionRejected
        val nowEpochSeconds = snapshotState.nowEpochSeconds
        // When configured, the server-signed snapshot is the ONLY source of truth while it
        // is authoritative — the same bounded offline grace as the policy helpers
        // (OFFLINE_GRACE_SECONDS past its own expiry). Past the grace the snapshot is stale
        // and every snapshot-driven field falls back to the local billing/auth state. A
        // rejected session (repeated 401s) trusts nothing local and locks premium features.
        val serverConfigured = ServerAuthorization.isConfigured
        val serverRejected = serverConfigured && sessionRejectedRaw
        val fields = AuthorizationPolicy.dashboardSnapshotFields(
            serverConfigured = serverConfigured,
            snapshot = signed,
            sessionRejected = sessionRejectedRaw,
            localTier = entitlement.subscription.tier,
            localEffectiveTier = entitlement.subscription.effective,
            localPaymentStatus = entitlement.subscription.payStatus,
            localTeam = entitlement.team.members,
            localSeats = entitlement.team.seats,
            nowEpochSeconds = nowEpochSeconds
        )
        val authoritative = fields.authoritative
        val tier = fields.tier
        val effective = fields.effectiveTier
        val payStatus = fields.paymentStatus
        val members = fields.team
        val seats = fields.seats
        val authUser = auth.authUser

        // 1. Determine baseline natural role (ignored when a signed decision exists)
        val matchingMember = authUser?.email?.trim()?.let { userEmail ->
            members.find { it.email.equals(userEmail, ignoreCase = true) && it.isActive }
        }
        val baselineNaturalRole = when {
            matchingMember != null -> matchingMember.role
            authUser?.role != null -> authUser.role
            else -> auth.assigned
        }
        val naturalRole = when {
            // Owner identity: test builds honor the allowlisted email directly; release builds
            // also default a Google-verified allowlisted owner account to OWNER (self-declared
            // inspector-form emails still never qualify in release).
            com.safetylog.app.data.auth.AuthorizationConfig.isAuthorizedOwner(authUser?.email) &&
                (TestControls.isEnabled ||
                    com.safetylog.app.data.auth.AuthorizationConfig.isVerifiedOwner(
                        authUser?.email,
                        authUser?.provider,
                        ServerAuthorization.isConfigured
                    )) ->
                UserRole.OWNER
            else -> baselineNaturalRole
        }

        val authoritativeRole = AuthorizationPolicy.resolveAuthoritativeRole(
            testControlsEnabled = TestControls.isEnabled,
            serverConfigured = ServerAuthorization.isConfigured,
            sessionRejected = serverRejected,
            authoritativeSnapshotRole = if (authoritative && signed != null) signed.role else null,
            authEmail = authUser?.email,
            authProvider = authUser?.provider,
            localRole = naturalRole
        )

        val role = if (!TestControls.isEnabled) {
            // Release: owner (and any authoritative role) may preview any lower role; the
            // preview override never escalates above the authoritative role.
            AuthorizationPolicy.resolvePreviewRole(authoritativeRole, auth.roleOverride)
        } else {
            if (authoritative && signed != null) {
                signed.role
            } else {
                com.safetylog.app.data.auth.AuthorizationConfig.sanitizeRole(auth.roleOverride ?: naturalRole, authUser?.email)
            }
        }

        DashboardUiState(
            equipmentList = core.summaries,
            searchQuery = core.query,
            activeFilter = core.filter,
            // Paid *subscription* in good standing only; AD_FREE removes ads but never
            // unlocks Pro quotas, matching BillingRepository.isProUser. Routed through the
            // shared policy so a rejected session grants no Pro from local flags.
            isProUser = AuthorizationPolicy.isProEntitlement(
                serverConfigured = serverConfigured,
                snapshot = signed,
                localIsPro = AuthorizationPolicy.isProTier(entitlement.subscription.effective),
                nowEpochSeconds = nowEpochSeconds,
                sessionRejected = sessionRejectedRaw
            ),
            subscriptionTier = tier,
            effectiveTier = effective,
            paymentStatus = payStatus,
            // Banner gating uses the same rule as the other screens: a cached signed
            // snapshot can grant ad-free within the bounded offline grace, never hides a
            // local paid grant, and with no snapshot the local billing flag decides.
            isAdFree = AuthorizationPolicy.resolveEffectiveAdFree(
                serverConfigured = serverConfigured,
                snapshot = signed,
                localAdFree = entitlement.subscription.effective.isAdFree,
                nowEpochSeconds = nowEpochSeconds,
                sessionRejected = sessionRejectedRaw
            ),
            canShareBetweenAccounts = AuthorizationPolicy.allowsSharingEntitlement(
                serverConfigured = serverConfigured,
                snapshot = signed,
                localAllowsSharing = entitlement.subscription.effective.allowsSharing,
                nowEpochSeconds = nowEpochSeconds,
                sessionRejected = sessionRejectedRaw
            ),
            canUseCompanyOAuth = !serverRejected && effective.isEnterprise && payStatus.isGoodStanding,
            companyOAuthConfig = entitlement.team.companyConfig,
            enterpriseSeats = seats,
            teamMembers = members,
            userRole = role,
            authoritativeRole = authoritativeRole,
            isAdminTestViewActive = auth.isTestView,
            authUser = authUser,
            assetRegistrationsThisMonth = entitlement.team.countThisMonth,
            freeLimit = entitlementManager.FREE_MONTHLY_LIMIT,
            isOnline = auth.online,
            isLoading = false,
            sessionRejected = serverRejected,
            canMutateNow = AuthorizationPolicy.privilegedActionAllowed(
                serverConfigured = serverConfigured,
                hasSignedSnapshot = signed != null,
                snapshotExpired = signed?.isExpired ?: true,
                online = auth.online,
                localFallbackAllowed = authorizationRepository.allowsLocalFallback,
                sessionRejected = serverRejected
            ),
            nowMillis = nowMillis
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = DashboardUiState()
    )

    init {
        // Re-check authority with the server when the dashboard is created. Background
        // sign-in already exchanges the ID token; this keeps a resumed session fresh.
        viewModelScope.launch {
            if (ServerAuthorization.isConfigured && networkMonitor?.isOnline?.value != false) {
                authorizationRepository.refresh()
            }
        }
        // Release-mode role previews must never survive sign-out or an account switch.
        viewModelScope.launch {
            var lastEmail: String? = authRepository.currentUser.value?.email?.trim()?.lowercase()
            authRepository.currentUser.collect { user ->
                val email = user?.email?.trim()?.lowercase()
                if (user == null || email != lastEmail) {
                    _userRoleOverride.value = null
                }
                lastEmail = email
            }
        }
        // Seat count is server-authoritative: keep the local billing seat limit in step
        // with the signed snapshot so a 10-seat organization is not capped at the local 5.
        viewModelScope.launch {
            authorizationRepository.snapshot.collect { signed ->
                if (ServerAuthorization.isConfigured && signed != null) {
                    billingRepository.syncSeatsFromAuthority(signed.seats)
                }
            }
        }
    }

    /**
     * Fail-closed gate for privileged mutations: with server authority enabled, a valid
     * signed snapshot AND connectivity are required. Offline inspections remain allowed.
     */
    private fun canMutate(allowVerifiedOwnerLocal: Boolean = false): Boolean {
        val signed = authorizationRepository.snapshot.value
        val current = authRepository.currentUser.value
        val sessionRejected = authorizationRepository.sessionRejected.value
        val ownerFallback = allowVerifiedOwnerLocal &&
            ServerAuthorization.isConfigured &&
            !sessionRejected &&
            com.safetylog.app.data.auth.AuthorizationConfig.isVerifiedOwner(
                current?.email,
                current?.provider,
                serverConfigured = ServerAuthorization.isConfigured
            )
        return com.safetylog.app.data.auth.AuthorizationPolicy.privilegedActionAllowed(
            serverConfigured = ServerAuthorization.isConfigured,
            hasSignedSnapshot = signed != null,
            snapshotExpired = signed?.isExpired ?: true,
            online = networkMonitor?.isOnline?.value != false,
            localFallbackAllowed = authorizationRepository.allowsLocalFallback,
            verifiedOwnerFallback = ownerFallback,
            sessionRejected = sessionRejected
        )
    }

    /** Public read of the privileged-mutation gate for shared form view models. */
    fun canMutateNow(): Boolean = canMutate()

    /**
     * Equipment add/edit/delete gate: a verified owner keeps local asset management
     * even when no fresh signed snapshot is available. Billing/team/server mutations keep
     * the strict [canMutateNow] gate.
     */
    fun canMutateEquipmentNow(): Boolean = canMutate(allowVerifiedOwnerLocal = true)

    /**
     * Fresh (non-Flow) Pro entitlement for the equipment form factories. Reads the
     * repositories directly because [uiState] only collects while a screen subscribes
     * (`WhileSubscribed`), so a Pro purchase or downgrade made while the form is open
     * must not read a stale frozen value.
     */
    fun isProUserNow(): Boolean {
        val serverConfigured = ServerAuthorization.isConfigured
        return AuthorizationPolicy.isProEntitlement(
            serverConfigured = serverConfigured,
            snapshot = authorizationRepository.snapshot.value,
            localIsPro = AuthorizationPolicy.isProTier(billingRepository.effectiveTier.value),
            sessionRejected = authorizationRepository.sessionRejected.value
        )
    }

    /**
     * Fresh (non-Flow) asset-management permission for the equipment form factories,
     * mirroring the dashboard's authoritative-role + preview-role + tier rules by reading
     * the repositories directly (so role/plan changes made while the form is open apply
     * immediately).
     */
    fun canManageAssetsNow(): Boolean {
        val serverConfigured = ServerAuthorization.isConfigured
        val signed = authorizationRepository.snapshot.value
        val sessionRejectedRaw = authorizationRepository.sessionRejected.value
        val sessionRejected = serverConfigured && sessionRejectedRaw
        val authUser = authRepository.currentUser.value
        val members = billingRepository.teamMembers.value
        val matchingMember = authUser?.email?.trim()?.let { email ->
            members.find { it.email.equals(email, ignoreCase = true) && it.isActive }
        }
        val baselineNaturalRole = when {
            matchingMember != null -> matchingMember.role
            authUser?.role != null -> authUser.role
            else -> authRepository.assignedRole.value
        }
        val naturalRole = when {
            com.safetylog.app.data.auth.AuthorizationConfig.isAuthorizedOwner(authUser?.email) &&
                (TestControls.isEnabled ||
                    com.safetylog.app.data.auth.AuthorizationConfig.isVerifiedOwner(
                        authUser?.email,
                        authUser?.provider,
                        serverConfigured
                    )) -> UserRole.OWNER
            else -> baselineNaturalRole
        }
        val authoritativeSnapshotRole = AuthorizationPolicy.cachedAuthoritativeSnapshot(
            serverConfigured = serverConfigured,
            snapshot = signed
        )?.role
        val authoritativeRole = AuthorizationPolicy.resolveAuthoritativeRole(
            testControlsEnabled = TestControls.isEnabled,
            serverConfigured = serverConfigured,
            sessionRejected = sessionRejected,
            authoritativeSnapshotRole = authoritativeSnapshotRole,
            authEmail = authUser?.email,
            authProvider = authUser?.provider,
            localRole = naturalRole
        )
        val role = if (!TestControls.isEnabled) {
            AuthorizationPolicy.resolvePreviewRole(authoritativeRole, _userRoleOverride.value)
        } else if (authoritativeSnapshotRole != null) {
            authoritativeSnapshotRole
        } else {
            com.safetylog.app.data.auth.AuthorizationConfig.sanitizeRole(
                _userRoleOverride.value ?: naturalRole,
                authUser?.email
            )
        }
        val status = AuthorizationPolicy.paywallTierStatus(
            serverConfigured = serverConfigured,
            snapshot = signed,
            sessionRejected = sessionRejectedRaw,
            localTier = billingRepository.currentTier.value,
            localEffectiveTier = billingRepository.effectiveTier.value,
            localPaymentStatus = billingRepository.paymentStatus.value
        )
        return AuthorizationPolicy.canManageAssetsOnTier(role, status.tier, status.effectiveTier)
    }

    /** Push the current signed snapshot's seat count into billing before seat-limited edits. */
    private fun syncSeatsFromSnapshot() {
        if (!ServerAuthorization.isConfigured) return
        val signed = authorizationRepository.snapshot.value ?: return
        billingRepository.syncSeatsFromAuthority(signed.seats)
    }

    fun onSearchQueryChanged(newQuery: String) {
        _searchQuery.value = newQuery
    }

    fun onFilterSelected(filter: FilterStatus) {
        _activeFilter.value = filter
    }

    fun signOut() {
        _userRoleOverride.value = null
        viewModelScope.launch {
            authRepository.signOut()
        }
    }

    /** Returns false when the deletion was refused (mutation gate or role); callers keep UI open. */
    fun deleteEquipment(equipment: EquipmentItem): Boolean {
        val state = uiState.value
        val canDelete = AuthorizationPolicy.canDeleteAssetsOnTier(
            state.userRole, state.subscriptionTier, state.effectiveTier
        )
        if (!canMutate(allowVerifiedOwnerLocal = true) || !canDelete) return false
        viewModelScope.launch {
            // Collect media paths before the cascade delete removes the inspection rows.
            val records = try {
                inspectionDao.getInspectionsInRange(0L, Long.MAX_VALUE)
                    .filter { it.equipmentId == equipment.id }
            } catch (_: Exception) {
                emptyList()
            }
            equipmentDao.deleteEquipment(equipment)
            reminderManager?.cancelReminder(equipment.id)
            // Delete signature/photo files only after the DB delete succeeded.
            try {
                mediaCleanup?.deleteForRecords(records)
            } catch (_: Exception) {
                // Orphaned media must not fail the user-visible delete.
            }
        }
        return true
    }

    fun createCalendarIntent(equipment: EquipmentItem): Intent? {
        return reminderManager?.createCalendarIntent(equipment)
    }

    fun rescheduleAllReminders() {
        viewModelScope.launch {
            val all = equipmentDao.getAllEquipment()
            reminderManager?.rescheduleAll(all.filter { it.reminderEnabled && it.nextReviewTimestamp > 0L })
        }
    }

    fun triggerTestNotification(): Boolean {
        return reminderManager?.sendTestNotification() ?: false
    }

    fun toggleAdminTestView() {
        _isAdminTestViewActive.value = !_isAdminTestViewActive.value
    }

    /** Applies a role selection/preview; returns false when ignored (state not ready / not allowed). */
    fun switchTestRole(role: UserRole): Boolean {
        if (!TestControls.isEnabled) {
            val state = uiState.value
            // Ignore taps before the first combined state emission resolves the real role.
            if (state.isLoading) return false
            val currentAuthoritative = state.authoritativeRole
            // Release: allow downward-only preview (higher ordinal = lower privilege). Never
            // mutate the repository and never escalate above the authoritative role.
            if (role.ordinal >= currentAuthoritative.ordinal) {
                _userRoleOverride.value = if (role == currentAuthoritative) null else role
                return true
            }
            return false
        }

        val currentEmail = authRepository.currentUser.value?.email ?: uiState.value.authUser?.email
        val sanitized = com.safetylog.app.data.auth.AuthorizationConfig.sanitizeRole(role, currentEmail)
        _userRoleOverride.value = sanitized
        viewModelScope.launch(Dispatchers.IO) {
            authRepository.updateUserRole(sanitized)
        }
        return true
    }

    fun resetRoleToDefault() {
        _userRoleOverride.value = null
    }

    /**
     * Billing mutations authorize against the AUTHORITATIVE role (not the read-only preview
     * override the paywall UI uses), so the role shown in the paywall and the role checked
     * here can never disagree. Organization Enterprise billing stays restricted to
     * canManageBilling; solo personal plans remain self-service for any role.
     */
    private fun billingMutationAllowed(): Boolean {
        if (!canMutate()) return false
        val state = uiState.value
        return !com.safetylog.app.ui.components.PaywallPolicy.corporateBillingRestricted(
            state.subscriptionTier,
            state.effectiveTier,
            state.authoritativeRole
        )
    }

    /** Returns false when refused (mutation gate / role); callers must not dismiss the paywall. */
    fun setSubscriptionTier(tier: SubscriptionTier, seats: Int = 5): Boolean {
        if (!billingMutationAllowed()) return false
        val currentRole = uiState.value.userRole
        billingRepository.setTier(tier)
        // Simulation-only: picking Enterprise used to hand out ACCOUNT_ADMIN even when
        // BillingRepository rejected the paid tier (which it always does in release).
        // Real Enterprise entitlements come from Play via handleValidPurchase(), so only
        // test builds may promote a role from a direct tier selection.
        if (TestControls.isEnabled && tier == SubscriptionTier.ENTERPRISE && currentRole != UserRole.OWNER) {
            billingRepository.setEnterpriseSeats(seats)
            _userRoleOverride.value = UserRole.ACCOUNT_ADMIN
            viewModelScope.launch(Dispatchers.IO) {
                authRepository.updateUserRole(UserRole.ACCOUNT_ADMIN)
            }
        }
        return true
    }

    /** Returns true when the checkout/fallback ran; false when refused or Play could not launch. */
    fun launchBillingFlow(activity: Activity, tier: SubscriptionTier, seats: Int = 5): Boolean {
        if (!billingMutationAllowed()) return false
        val currentRole = uiState.value.userRole
        val accountEmail = authRepository.currentUser.value?.email ?: uiState.value.authUser?.email
        val launched = billingRepository.launchBillingFlow(
            activity = activity,
            tier = tier,
            enterpriseSeats = seats,
            obfuscatedAccountId = accountEmail?.let(BillingRepository::obfuscatedAccountId)
        )
        if (!launched && TestControls.isEnabled) {
            // In dev / test fallback, update role for enterprise simulation
            if (tier == SubscriptionTier.ENTERPRISE && currentRole != UserRole.OWNER) {
                _userRoleOverride.value = UserRole.ACCOUNT_ADMIN
                viewModelScope.launch(Dispatchers.IO) {
                    authRepository.updateUserRole(UserRole.ACCOUNT_ADMIN)
                }
            }
        }
        // Debug builds treat the local simulation fallback as success (mirrors BillingRepository).
        return launched || TestControls.isEnabled
    }

    fun cancelSubscription(): Boolean {
        if (!billingMutationAllowed()) return false
        billingRepository.cancelSubscription()
        return true
    }

    fun markPaymentFailed(): Boolean {
        if (!billingMutationAllowed()) return false
        billingRepository.markPaymentFailed()
        return true
    }

    fun reactivateSubscription(): Boolean {
        if (!billingMutationAllowed()) return false
        billingRepository.reactivateSubscription()
        return true
    }

    /** Returns false when refused by the mutation gate or role; callers must not toast success. */
    fun saveCompanyOAuthConfig(config: CompanyOAuthConfig): Boolean {
        if (!canMutate()) return false
        if (!uiState.value.userRole.canManageSettings) return false
        // Webhook secrets are Keystore-encrypted before persistence; keep that work off Main.
        viewModelScope.launch(Dispatchers.IO) {
            billingRepository.saveCompanyOAuthConfig(config)
        }
        return true
    }

    suspend fun addTeamMember(email: String, name: String, role: UserRole): Result<TeamMember> {
        if (!canMutate()) return Result.failure(IllegalStateException("Authorization check required"))
        val currentRole = uiState.value.userRole
        if (!currentRole.canManageTeam) {
            return Result.failure(IllegalStateException("You do not have permission to manage team members."))
        }
        if (role == UserRole.OWNER) {
            return Result.failure(IllegalArgumentException("The Owner role cannot be assigned to team members."))
        }
        if (role == UserRole.ACCOUNT_ADMIN && !currentRole.canChangeAdminPermissions) {
            return Result.failure(IllegalStateException("Managers cannot assign the Account Admin role. Only Account Admins and the Owner can grant administrative permissions."))
        }
        syncSeatsFromSnapshot()
        val previous = billingRepository.teamMembers.value
        // Roster saves Keystore-encrypt the member list; keep that off Main.
        val result = withContext(Dispatchers.IO) {
            billingRepository.addTeamMember(email, name, role)
        }
        if (result.isFailure) return result
        val serverError = syncRosterToServer()
        if (serverError != null) {
            withContext(Dispatchers.IO) {
                billingRepository.saveTeamMembersToPrefs(previous)
            }
            return Result.failure(serverError)
        }
        triggerRosterCloudSync()
        return result
    }

    suspend fun updateTeamMember(id: String, email: String, name: String, role: UserRole, isActive: Boolean): Result<TeamMember> {
        if (!canMutate()) return Result.failure(IllegalStateException("Authorization check required"))
        val currentRole = uiState.value.userRole
        if (!currentRole.canManageTeam) {
            return Result.failure(IllegalStateException("You do not have permission to manage team members."))
        }
        val existing = billingRepository.teamMembers.value.find { it.id == id }
            ?: return Result.failure(NoSuchElementException("Team member not found."))

        if (existing.role == UserRole.OWNER) {
            return Result.failure(IllegalStateException("The Owner account cannot be modified."))
        }
        if (existing.role == UserRole.ACCOUNT_ADMIN && !currentRole.canChangeAdminPermissions) {
            return Result.failure(IllegalStateException("Managers cannot edit Account Admins."))
        }
        if (role == UserRole.OWNER) {
            return Result.failure(IllegalArgumentException("The Owner role cannot be assigned."))
        }
        if (role == UserRole.ACCOUNT_ADMIN && !currentRole.canChangeAdminPermissions) {
            return Result.failure(IllegalStateException("Managers cannot promote members to Account Admin."))
        }
        syncSeatsFromSnapshot()
        val previous = billingRepository.teamMembers.value
        // Roster saves Keystore-encrypt the member list; keep that off Main.
        val result = withContext(Dispatchers.IO) {
            billingRepository.updateTeamMember(id, email, name, role, isActive)
        }
        if (result.isFailure) return result
        val serverError = syncRosterToServer()
        if (serverError != null) {
            withContext(Dispatchers.IO) {
                billingRepository.saveTeamMembersToPrefs(previous)
            }
            return Result.failure(serverError)
        }
        triggerRosterCloudSync()
        return result
    }

    suspend fun removeTeamMember(id: String): Result<Boolean> {
        if (!canMutate()) return Result.failure(IllegalStateException("Authorization check required"))
        val currentRole = uiState.value.userRole
        if (!currentRole.canManageTeam) {
            return Result.failure(IllegalStateException("You do not have permission to manage team members."))
        }
        val existing = billingRepository.teamMembers.value.find { it.id == id }
            ?: return Result.failure(NoSuchElementException("Team member not found."))

        if (existing.role == UserRole.OWNER) {
            return Result.failure(IllegalStateException("The Owner account cannot be removed."))
        }
        if (existing.role == UserRole.ACCOUNT_ADMIN && !currentRole.canChangeAdminPermissions) {
            return Result.failure(IllegalStateException("Managers cannot remove Account Admins."))
        }
        val previous = billingRepository.teamMembers.value
        // Roster saves Keystore-encrypt the member list; keep that off Main.
        val result = withContext(Dispatchers.IO) {
            billingRepository.removeTeamMember(id)
        }
        if (result.isFailure) return result
        val serverError = syncRosterToServer()
        if (serverError != null) {
            withContext(Dispatchers.IO) {
                billingRepository.saveTeamMembersToPrefs(previous)
            }
            return Result.failure(serverError)
        }
        triggerRosterCloudSync()
        return result
    }

    /** Push the (already mutated) roster to the server; returns an error to roll back on. */
    private suspend fun syncRosterToServer(): Throwable? {
        if (!ServerAuthorization.isConfigured) return null
        return when (val result = authorizationRepository.updateTeam(billingRepository.teamMembers.value)) {
            is ApiResult.Success -> null
            is ApiResult.HttpError -> IllegalStateException("Server rejected the roster change: ${result.message}")
            is ApiResult.NetworkError -> IllegalStateException("Roster changes require a connection to the authorization server.")
            is ApiResult.InvalidResponse -> IllegalStateException("Invalid response from the authorization server.")
        }
    }

    private fun triggerRosterCloudSync() {
        val syncEngine = teamSyncEngine ?: return
        val config = billingRepository.companyOAuthConfig.value
        val members = billingRepository.teamMembers.value
        viewModelScope.launch {
            if (config.cloudDriveFolderUri.isNotBlank()) {
                syncEngine.saveTeamRosterToCloudDrive(config.cloudDriveFolderUri, members)
            }
            if (config.webhookUrl.isNotBlank()) {
                syncEngine.dispatchTeamRosterToWebhook(config, members)
            }
        }
    }

    fun purgeAllEquipmentForCleanTesting() {
        if (!TestControls.isEnabled) return
        viewModelScope.launch {
            val all = equipmentDao.getAllEquipment()
            all.forEach { equipmentDao.deleteEquipment(it) }
        }
    }

    fun loadTestSandboxAssets() {
        if (!TestControls.isEnabled) return
        viewModelScope.launch {
            val existing = equipmentDao.getAllEquipment()
            val existingTags = existing.map { it.tagId }.toSet()
            val now = System.currentTimeMillis()
            val thirtyDays = 30L * 24 * 3600 * 1000
            val sevenDays = 7L * 24 * 3600 * 1000
            val dateFormat = SimpleDateFormat("MMM dd, yyyy", Locale.US)
            val date30 = dateFormat.format(Date(now + thirtyDays))
            val date7 = dateFormat.format(Date(now + sevenDays))

            val defaults = listOf(
                EquipmentItem(
                    tagId = "FE-001",
                    locationDescription = "Main Warehouse, East Pillar 4",
                    equipmentType = "10lb ABC Dry Chemical",
                    serialNumber = "AMX-89421",
                    installDate = "2023-04-12",
                    assignedChecklist = "Fire Extinguisher",
                    reviewFrequency = "Monthly",
                    assignedReviewDate = date30,
                    assignedReviewTime = "09:00 AM",
                    nextReviewTimestamp = now + thirtyDays
                ),
                EquipmentItem(
                    tagId = "FE-002",
                    locationDescription = "Server Room, Rack 2 Entry",
                    equipmentType = "5lb CO2 Extinguisher",
                    serialNumber = "CD-44120",
                    installDate = "2023-08-20",
                    assignedChecklist = "Fire Extinguisher",
                    reviewFrequency = "Monthly",
                    assignedReviewDate = date30,
                    assignedReviewTime = "10:00 AM",
                    nextReviewTimestamp = now + thirtyDays
                ),
                EquipmentItem(
                    tagId = "FE-003",
                    locationDescription = "Kitchen Cafeteria, East Exit",
                    equipmentType = "Class K Wet Chemical",
                    serialNumber = "K-99124",
                    installDate = "2024-01-15",
                    assignedChecklist = "Fire Extinguisher",
                    reviewFrequency = "Monthly",
                    assignedReviewDate = date30,
                    assignedReviewTime = "02:00 PM",
                    nextReviewTimestamp = now + thirtyDays
                ),
                EquipmentItem(
                    tagId = "AED-01",
                    locationDescription = "Main Lobby Reception Desk",
                    equipmentType = "AED Defibrillator",
                    serialNumber = "ZOLL-33291",
                    installDate = "2024-02-10",
                    assignedChecklist = "AED Defibrillator",
                    reviewFrequency = "Monthly",
                    assignedReviewDate = date30,
                    assignedReviewTime = "09:00 AM",
                    nextReviewTimestamp = now + thirtyDays
                ),
                EquipmentItem(
                    tagId = "EL-101",
                    locationDescription = "Stairwell B Emergency Exit",
                    equipmentType = "Emergency Light Unit",
                    serialNumber = "EL-77210",
                    installDate = "2024-03-01",
                    assignedChecklist = "Emergency Lighting",
                    reviewFrequency = "Monthly",
                    assignedReviewDate = date30,
                    assignedReviewTime = "11:00 AM",
                    nextReviewTimestamp = now + thirtyDays
                ),
                EquipmentItem(
                    tagId = "EW-01",
                    locationDescription = "Battery Storage & Chemical Bay",
                    equipmentType = "Emergency Eyewash Station",
                    serialNumber = "EW-44912",
                    installDate = "2024-04-18",
                    assignedChecklist = "Emergency Eye Wash",
                    reviewFrequency = "Weekly",
                    assignedReviewDate = date7,
                    assignedReviewTime = "08:30 AM",
                    nextReviewTimestamp = now + sevenDays
                )
            )
            defaults.filter { it.tagId !in existingTags }.forEach {
                equipmentDao.upsertEquipment(it)
            }
        }
    }

    class Factory(
        private val equipmentDao: EquipmentDao,
        private val inspectionDao: InspectionDao,
        private val entitlementManager: EntitlementManager,
        private val billingRepository: BillingRepository,
        private val authRepository: AuthRepository,
        private val authorizationRepository: com.safetylog.app.data.auth.AuthorizationRepository,
        private val teamSyncEngine: TeamSyncEngine? = null,
        private val reminderManager: InspectionReminderManager? = null,
        private val networkMonitor: com.safetylog.app.util.NetworkMonitor? = null,
        private val mediaCleanup: com.safetylog.app.data.InspectionMediaCleanup? = null
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return DashboardViewModel(
                equipmentDao,
                inspectionDao,
                entitlementManager,
                billingRepository,
                authRepository,
                authorizationRepository,
                teamSyncEngine,
                reminderManager,
                networkMonitor,
                mediaCleanup
            ) as T
        }
    }
}

