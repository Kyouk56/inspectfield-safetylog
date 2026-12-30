package com.safetylog.app.ui.auth

import android.content.Context
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.safetylog.app.data.BillingRepository
import com.safetylog.app.data.auth.*
import com.safetylog.app.data.dao.ProfileDao
import com.safetylog.app.ui.components.PaywallPolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Billing-gate role resolution mirroring the Dashboard: the cached signed snapshot wins
 * within its offline grace; a rejected session is USER; a release build with the server
 * configured but no authoritative snapshot never trusts a stale local role (USER). Test
 * builds keep local role fallback.
 */
internal fun resolveBillingGateRole(
    serverConfigured: Boolean,
    snapshot: AuthorizationSnapshot?,
    localRole: UserRole?,
    sessionRejected: Boolean,
    testControlsEnabled: Boolean,
    nowEpochSeconds: Long,
    verifiedOwner: Boolean = false
): UserRole {
    if (serverConfigured && sessionRejected) return UserRole.USER
    val authoritative = AuthorizationPolicy.cachedAuthoritativeSnapshot(
        serverConfigured = serverConfigured,
        snapshot = snapshot,
        nowEpochSeconds = nowEpochSeconds
    )
    if (authoritative != null) return authoritative.role
    if (!testControlsEnabled) {
        // Release builds fail closed without an authoritative snapshot: only a verified
        // owner in a server-configured build keeps OWNER; non-server builds are USER.
        return if (serverConfigured && verifiedOwner) UserRole.OWNER else UserRole.USER
    }
    return localRole ?: UserRole.USER
}

@Immutable
data class AuthUiState(
    val currentUser: AuthUser? = null,
    val isLoading: Boolean = false,
    val isRunningDiagnostics: Boolean = false,
    val errorMessage: String? = null,
    val successMessage: String? = null,
    val securityTelemetry: Map<String, String> = emptyMap(),
    val keystoreDiagnostics: KeystoreDiagnostics? = null,
    val canUseCompanyOAuth: Boolean = false,
    val isAdFree: Boolean = false,
    val enterpriseSeats: Int = 5,
    val paymentStatus: PaymentStatus = PaymentStatus.ACTIVE,
    val subscriptionTier: SubscriptionTier = SubscriptionTier.FREE,
    val effectiveTier: SubscriptionTier = subscriptionTier,
    val companyOAuthConfig: CompanyOAuthConfig = CompanyOAuthConfig(),
    val googleClientId: String? = null,
    val isSandboxMode: Boolean = false
) {
    val isAuthenticated: Boolean get() = currentUser != null
}

class AuthViewModel(
    private val authRepository: AuthRepository,
    private val profileDao: ProfileDao,
    private val billingRepository: BillingRepository? = null
) : ViewModel() {

    private val _errorMessage = MutableStateFlow<String?>(null)
    private val _successMessage = MutableStateFlow<String?>(null)
    private val _keystoreDiagnostics = MutableStateFlow<KeystoreDiagnostics?>(null)
    private val _isRunningDiagnostics = MutableStateFlow(false)

    val uiState: StateFlow<AuthUiState> = combine(
        authRepository.currentUser,
        authRepository.isLoading,
        _errorMessage,
        _successMessage,
        combine(_keystoreDiagnostics, _isRunningDiagnostics) { diag, running -> Pair(diag, running) },
        billingRepository?.canUseCompanyOAuth ?: MutableStateFlow(false),
        billingRepository?.isAdFree ?: MutableStateFlow(false),
        billingRepository?.enterpriseSeats ?: MutableStateFlow(5),
        billingRepository?.paymentStatus ?: MutableStateFlow(PaymentStatus.ACTIVE),
        billingRepository?.currentTier ?: MutableStateFlow(SubscriptionTier.FREE),
        billingRepository?.companyOAuthConfig ?: MutableStateFlow(CompanyOAuthConfig()),
        // Both flows are backed by AuthRepository's cached snapshots, resolved on Dispatchers.IO.
        // No Keystore decrypt runs in this transform on the Main thread.
        authRepository.effectiveGoogleClientId,
        authRepository.sandboxMode,
        billingRepository?.effectiveTier ?: MutableStateFlow(SubscriptionTier.FREE)
    ) { args: Array<Any?> ->
        val user = args[0] as? AuthUser
        val loading = args[1] as Boolean
        val error = args[2] as? String
        val success = args[3] as? String
        @Suppress("UNCHECKED_CAST")
        val diagPair = args[4] as Pair<KeystoreDiagnostics?, Boolean>
        val (diagnostics, runningDiag) = diagPair
        val canCompanyOAuth = args[5] as Boolean
        val adFree = args[6] as Boolean
        val seats = args[7] as Int
        val payStatus = args[8] as PaymentStatus
        val tier = args[9] as SubscriptionTier
        val companyConfig = args[10] as CompanyOAuthConfig
        val googleClientId = args[11] as? String
        val sandboxActive = args[12] as Boolean
        val effectiveTier = args[13] as SubscriptionTier

        AuthUiState(
            currentUser = user,
            isLoading = loading,
            isRunningDiagnostics = runningDiag,
            errorMessage = error,
            successMessage = success,
            securityTelemetry = authRepository.securityTelemetry,
            keystoreDiagnostics = diagnostics,
            canUseCompanyOAuth = canCompanyOAuth,
            isAdFree = adFree,
            enterpriseSeats = seats,
            paymentStatus = payStatus,
            subscriptionTier = tier,
            effectiveTier = effectiveTier,
            companyOAuthConfig = companyConfig,
            googleClientId = googleClientId,
            isSandboxMode = sandboxActive
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = AuthUiState(
            currentUser = authRepository.currentUser.value,
            securityTelemetry = authRepository.securityTelemetry,
            canUseCompanyOAuth = billingRepository?.canUseCompanyOAuth?.value ?: false,
            isAdFree = billingRepository?.isAdFree?.value ?: false,
            enterpriseSeats = billingRepository?.enterpriseSeats?.value ?: 5,
            paymentStatus = billingRepository?.paymentStatus?.value ?: PaymentStatus.ACTIVE,
            subscriptionTier = billingRepository?.currentTier?.value ?: SubscriptionTier.FREE,
            effectiveTier = billingRepository?.effectiveTier?.value ?: SubscriptionTier.FREE,
            companyOAuthConfig = billingRepository?.companyOAuthConfig?.value ?: CompanyOAuthConfig(),
            googleClientId = authRepository.getEffectiveGoogleClientId(),
            isSandboxMode = authRepository.isSandboxMode()
        )
    )

    init {
        runKeystoreDiagnostics(showSuccessSnackbar = false)
    }

    fun runKeystoreDiagnostics(showSuccessSnackbar: Boolean = true) {
        viewModelScope.launch {
            _isRunningDiagnostics.value = true
            val diag = withContext(Dispatchers.Default) {
                authRepository.runKeystoreDiagnostics()
            }
            _keystoreDiagnostics.value = diag
            _isRunningDiagnostics.value = false
            // Republish cached security telemetry on demand (diagnostics were just verified)
            authRepository.refreshSecurityTelemetry()
            if (diag.isFunctional) {
                if (showSuccessSnackbar) {
                    _successMessage.value = "Keystore verified: AES-256-GCM cipher operational (${diag.latencyMs}ms)"
                }
            } else {
                _errorMessage.value = "Keystore alert: ${diag.errorMessage ?: "Hardware check failed"}"
            }
        }
    }

    fun signInWithGoogle(context: Context, serverClientId: String? = null) {
        viewModelScope.launch {
            _errorMessage.value = null
            val profile = profileDao.getProfileOnce()
            val fallbackName = profile?.inspectorName?.takeIf { it.isNotBlank() } ?: "Safety Inspector"
            val fallbackEmail = profile?.contactEmail?.takeIf { it.isNotBlank() } ?: ""
            when (val result = authRepository.signInWithGoogle(
                context = context,
                serverClientId = serverClientId,
                fallbackDisplayName = fallbackName,
                fallbackEmail = fallbackEmail
            )) {
                is AuthResult.Success -> {
                    _successMessage.value = "Securely signed in as ${result.user.displayName}"
                    authRepository.syncWithInspectorProfile(profileDao)
                }
                is AuthResult.Error -> {
                    _errorMessage.value = result.message
                }
                is AuthResult.Cancelled -> {
                    // User cancelled prompt
                }
            }
        }
    }

    fun saveCustomGoogleClientId(clientId: String?) {
        // EncryptedSharedPreferences write (and cache refresh) must stay off the main thread.
        viewModelScope.launch(Dispatchers.IO) {
            authRepository.setCustomGoogleClientId(clientId)
            _successMessage.value = if (clientId.isNullOrBlank()) "Cleared custom Google Client ID" else "Saved Google OAuth Client ID"
        }
    }

    fun setSandboxMode(enabled: Boolean) {
        // Keystore-backed flag write (and cache refresh) must stay off the main thread.
        viewModelScope.launch(Dispatchers.IO) {
            authRepository.setSandboxMode(enabled)
            _successMessage.value = if (enabled) "Sandbox Mode enabled (local offline session)" else "Live Google Cloud OAuth enabled"
        }
    }

    fun signInWithEmail(name: String, email: String, role: UserRole = UserRole.USER, password: String? = null) {
        viewModelScope.launch {
            _errorMessage.value = null
            when (val result = authRepository.signInWithEmail(name, email, role, password)) {
                is AuthResult.Success -> {
                    _successMessage.value = "Securely signed in as ${result.user.displayName}"
                    authRepository.syncWithInspectorProfile(profileDao)
                }
                is AuthResult.Error -> {
                    _errorMessage.value = result.message
                }
                is AuthResult.Cancelled -> {}
            }
        }
    }

    fun signInSandbox() {
        viewModelScope.launch {
            _errorMessage.value = null
            val profile = profileDao.getProfileOnce()
            val fallbackName = profile?.inspectorName?.takeIf { it.isNotBlank() } ?: "Safety Inspector"
            val fallbackEmail = profile?.contactEmail?.takeIf { it.isNotBlank() } ?: ""
            when (val result = authRepository.signInSandbox(
                fallbackDisplayName = fallbackName,
                fallbackEmail = fallbackEmail,
                provider = AuthProvider.GOOGLE
            )) {
                is AuthResult.Success -> {
                    _successMessage.value = "Verified local session active: ${result.user.displayName}"
                    authRepository.syncWithInspectorProfile(profileDao)
                }
                is AuthResult.Error -> {
                    _errorMessage.value = result.message
                }
                is AuthResult.Cancelled -> {}
            }
        }
    }

    fun getEffectiveGoogleClientId(): String? = authRepository.getEffectiveGoogleClientId()

    fun signInWithMicrosoft(email: String = "officer@apexcommercial.onmicrosoft.com") {
        viewModelScope.launch {
            _errorMessage.value = null
            when (val result = authRepository.signInWithMicrosoft(email = email)) {
                is AuthResult.Success -> {
                    _successMessage.value = "Microsoft SSO connected: ${result.user.displayName}"
                    authRepository.syncWithInspectorProfile(profileDao)
                }
                is AuthResult.Error -> {
                    _errorMessage.value = result.message
                }
                is AuthResult.Cancelled -> {}
            }
        }
    }

    fun signInWithCorporateSso(domain: String, officerName: String) {
        viewModelScope.launch {
            _errorMessage.value = null

            // Self-service verification: Company OAuth is locked behind Enterprise!
            if (billingRepository?.canUseCompanyOAuth?.value != true) {
                _errorMessage.value = "Enterprise Subscription Required: Corporate SSO and Company OAuth domains require an active Enterprise subscription ($0.50/seat/mo). Please upgrade below."
                return@launch
            }

            if (domain.isBlank()) {
                _errorMessage.value = "Please enter a corporate domain (e.g. acmefire.com)"
                return@launch
            }
            when (val result = authRepository.signInWithCorporateSso(domain, officerName)) {
                is AuthResult.Success -> {
                    _successMessage.value = "Corporate SSO connected for $domain"
                    authRepository.syncWithInspectorProfile(profileDao)
                }
                is AuthResult.Error -> {
                    _errorMessage.value = result.message
                }
                is AuthResult.Cancelled -> {}
            }
        }
    }

    fun signInWithEnterprise(domain: String, officerName: String) {
        signInWithCorporateSso(domain, officerName)
    }

    /**
     * App-level privileged-mutation gate (mirrors DashboardViewModel): with server authority
     * enabled a valid signed snapshot AND connectivity are required; debug builds without a
     * server keep the local fallback. Returns false if the app/session state is unavailable.
     */
    private fun canMutateNow(): Boolean {
        val app = runCatching { com.safetylog.app.SafetyLogApp.instance }.getOrNull()
        val authorization = app?.authorizationRepository
        val signed = authorization?.snapshot?.value
        return AuthorizationPolicy.privilegedActionAllowed(
            serverConfigured = com.safetylog.app.util.ServerAuthorization.isConfigured,
            hasSignedSnapshot = signed != null,
            snapshotExpired = signed?.isExpired ?: true,
            online = app?.networkMonitor?.isOnline?.value != false,
            localFallbackAllowed = authorization?.allowsLocalFallback
                ?: (com.safetylog.app.util.TestControls.isEnabled &&
                    !com.safetylog.app.util.ServerAuthorization.isConfigured),
            sessionRejected = authorization?.sessionRejected?.value == true
        )
    }

    /** Defense-in-depth billing gate: mutation gate AND corporate-billing role restriction. */
    private fun billingMutationAllowed(): Boolean {
        if (!canMutateNow()) return false
        val repository = billingRepository ?: return false
        val app = runCatching { com.safetylog.app.SafetyLogApp.instance }.getOrNull()
        val authorization = app?.authorizationRepository
        val now = AuthorizationPolicy.currentEpochSeconds()
        val serverConfigured = com.safetylog.app.util.ServerAuthorization.isConfigured
        val signedSnapshot = authorization?.snapshot?.value
        val sessionRejected = authorization?.sessionRejected?.value == true
        // Same snapshot/grace/rejection-tier rule as the paywall UI and Dashboard gate so
        // the Enterprise restriction is evaluated against the authoritative tier.
        val status = AuthorizationPolicy.paywallTierStatus(
            serverConfigured = serverConfigured,
            snapshot = signedSnapshot,
            sessionRejected = sessionRejected,
            localTier = repository.currentTier.value,
            localEffectiveTier = repository.effectiveTier.value,
            localPaymentStatus = repository.paymentStatus.value,
            nowEpochSeconds = now
        )
        val currentUser = authRepository.currentUser.value
        val role = resolveBillingGateRole(
            serverConfigured = serverConfigured,
            snapshot = signedSnapshot,
            localRole = currentUser?.role,
            sessionRejected = sessionRejected,
            testControlsEnabled = com.safetylog.app.util.TestControls.isEnabled,
            nowEpochSeconds = now,
            verifiedOwner = AuthorizationConfig.isVerifiedOwner(
                currentUser?.email,
                currentUser?.provider,
                serverConfigured = serverConfigured
            )
        )
        return !PaywallPolicy.corporateBillingRestricted(
            tier = status.tier,
            effectiveTier = status.effectiveTier,
            userRole = role
        )
    }

    /** Returns false when refused (mutation gate / corporate role); callers must not dismiss. */
    fun setSubscriptionTier(tier: SubscriptionTier, seats: Int = 5): Boolean {
        if (!billingMutationAllowed()) return false
        val repository = billingRepository ?: return false
        repository.setTier(tier)
        if (tier == SubscriptionTier.ENTERPRISE) {
            repository.setEnterpriseSeats(seats)
        }
        return true
    }

    /**
     * Returns false when refused by the billing gate or Play billing could not launch so the
     * paywall stays open with the unavailable-billing toast. Debug builds treat the local
     * simulation fallback as success.
     */
    fun launchBillingFlow(activity: android.app.Activity, tier: SubscriptionTier, seats: Int = 5): Boolean {
        if (!billingMutationAllowed()) return false
        val repository = billingRepository ?: return false
        return repository.launchBillingFlow(activity, tier, seats) || com.safetylog.app.util.TestControls.isEnabled
    }

    fun cancelSubscription() {
        if (!billingMutationAllowed()) return
        billingRepository?.cancelSubscription()
    }

    fun markPaymentFailed() {
        if (!billingMutationAllowed()) return
        billingRepository?.markPaymentFailed()
    }

    fun reactivateSubscription() {
        if (!billingMutationAllowed()) return
        billingRepository?.reactivateSubscription()
    }

    fun syncInspectorProfile() {
        viewModelScope.launch {
            authRepository.syncWithInspectorProfile(profileDao, forceOverwrite = true)
            _successMessage.value = "Inspector profile updated with verified OAuth identity."
        }
    }

    fun signOut() {
        viewModelScope.launch {
            authRepository.signOut()
            _successMessage.value = "Signed out. Encrypted session tokens destroyed."
        }
    }

    fun clearMessages() {
        _errorMessage.value = null
        _successMessage.value = null
    }

    /** Clear only the error; clearing both here cancelled the other snackbar effect. */
    fun clearErrorMessage() {
        _errorMessage.value = null
    }

    /** Clear only the success message; see [clearErrorMessage]. */
    fun clearSuccessMessage() {
        _successMessage.value = null
    }

    class Factory(
        private val authRepository: AuthRepository,
        private val profileDao: ProfileDao,
        private val billingRepository: BillingRepository? = null
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return AuthViewModel(authRepository, profileDao, billingRepository) as T
        }
    }
}
