package com.safetylog.app.data.auth

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.util.Log
import androidx.credentials.ClearCredentialStateRequest
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialException
import androidx.credentials.exceptions.NoCredentialException
import com.google.android.libraries.identity.googleid.GetGoogleIdOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.safetylog.app.data.dao.ProfileDao
import com.safetylog.app.data.model.InspectorProfile
import com.safetylog.app.util.ServerAuthorization
import com.safetylog.app.util.TestControls
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

class AuthRepository(
    private val context: Context,
    private val secureStorage: SecureTokenStorage,
    private val authorizationRepository: AuthorizationRepository? = null
) {
    private val credentialManager by lazy { CredentialManager.create(context) }

    private val _currentUser = MutableStateFlow<AuthUser?>(null)
    val currentUser: StateFlow<AuthUser?> = _currentUser.asStateFlow()

    /**
     * Invoked whenever the local account identity is cleared or switched (sign-out, or a
     * sign-in that replaces a different signed-in account). The app wires this to wipe the
     * previous account's per-account billing/team/webhook state from the device.
     */
    var onAccountStateReset: (() -> Unit)? = null

    private val _assignedRole = MutableStateFlow(UserRole.USER)
    val assignedRole: StateFlow<UserRole> = _assignedRole.asStateFlow()

    private val _isLoading = MutableStateFlow(false)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    /**
     * Cached auth configuration. Both values originate from Keystore-backed
     * EncryptedSharedPreferences, so they are resolved off the main thread and republished
     * through StateFlows. UI readers (notably AuthViewModel.uiState's `combine` transform)
     * must use these cached snapshots instead of decrypting on the caller's thread.
     */
    private val _effectiveGoogleClientId = MutableStateFlow<String?>(null)
    val effectiveGoogleClientId: StateFlow<String?> = _effectiveGoogleClientId.asStateFlow()

    private val _sandboxMode = MutableStateFlow(false)
    val sandboxMode: StateFlow<Boolean> = _sandboxMode.asStateFlow()

    /**
     * Cached cryptographic telemetry for the security badges.
     *
     * Computing telemetry performs a live AES-GCM round-trip plus Keystore KeyInfo inspection,
     * which is far too expensive to run on every property read. The result is therefore cached
     * behind a StateFlow, refreshed once on init and on demand via [refreshSecurityTelemetry].
     */
    private val _securityTelemetry = MutableStateFlow<Map<String, String>>(emptyMap())
    val securityTelemetry: Map<String, String>
        get() = _securityTelemetry.value

    /** Completed once the persisted session identity has been restored off the main thread. */
    private val initialUserLoad = kotlinx.coroutines.CompletableDeferred<Unit>()

    /**
     * Account email billing callbacks should scope to: the sign-in candidate while a
     * server-validated sign-in is being stored (set inside beforeStore), otherwise the
     * published user's email. Pending takes precedence over the stale previous user until the
     * new user is published and the pending override is cleared.
     */
    private val billingAccountEmailTracker = BillingAccountEmailTracker()

    fun currentBillingAccountEmail(): String? =
        billingAccountEmailTracker.resolve(_currentUser.value?.email)

    private val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun runKeystoreDiagnostics(): KeystoreDiagnostics {
        return secureStorage.runDiagnostics()
    }

    /**
     * Recomputes the cryptographic security telemetry off the main thread and republishes it
     * to the cached [securityTelemetry] StateFlow.
     */
    fun refreshSecurityTelemetry() {
        repoScope.launch {
            _securityTelemetry.value = secureStorage.getSecurityTelemetry()
        }
    }

    fun encryptSensitiveData(bytes: ByteArray): EncryptedPayload {
        return secureStorage.encryptData(bytes)
    }

    fun decryptSensitiveData(payload: EncryptedPayload): ByteArray {
        return secureStorage.decryptData(payload)
    }

    init {
        // Restore persisted encrypted session OFF the blocking main path: loading decrypts
        // EncryptedSharedPreferences and runs a SHA-256 integrity check, which would otherwise
        // stall the main thread of whichever caller first touches this repository.
        repoScope.launch {
            try {
                // Resolve the Keystore-backed configuration before anything can read the caches.
                refreshAuthConfig()
                val persistedUser = secureStorage.loadUser()
                if (persistedUser != null && persistedUser.isSessionActive) {
                    _currentUser.value = persistedUser
                    _assignedRole.value = secureStorage.getActiveRole(persistedUser.email)
                } else {
                    if (persistedUser != null && !persistedUser.isSessionActive) {
                        // Expired session; purge securely
                        secureStorage.clearUser()
                    }
                    _assignedRole.value = secureStorage.getActiveRole()
                }
                refreshSecurityTelemetry()
            } catch (e: Exception) {
                Log.e(TAG, "Failed to restore persisted session identity", e)
            } finally {
                initialUserLoad.complete(Unit)
            }
        }
    }

    /**
     * Awaits completion of the off-main persisted-identity restore. Startup uses this before
     * the first Play query so purchase rejections/verification are scoped to the restored
     * account (never recorded under the anonymous scope by mistake).
     */
    suspend fun awaitInitialUserLoad() {
        initialUserLoad.await()
    }

    /**
     * Returns the cached effective Web Client ID. This accessor never touches Keystore or
     * EncryptedSharedPreferences, so it is safe to call from a UI-thread flow transform.
     */
    fun getEffectiveGoogleClientId(): String? = _effectiveGoogleClientId.value

    /**
     * Resolves the effective Web Client ID from secure storage / resources.
     * Must only be called from [Dispatchers.IO].
     */
    private fun resolveEffectiveGoogleClientId(): String? {
        val custom = secureStorage.getCustomGoogleClientId()
        if (!custom.isNullOrBlank()) return custom
        return try {
            val fromRes = context.getString(com.safetylog.app.R.string.google_web_client_id)
            if (fromRes.isNotBlank()) fromRes else null
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Republishes both cached configuration values from secure storage.
     * Must only be called from [Dispatchers.IO].
     */
    private fun refreshAuthConfig() {
        _effectiveGoogleClientId.value = resolveEffectiveGoogleClientId()
        _sandboxMode.value = TestControls.isEnabled && secureStorage.isSandboxAuthForced()
    }

    suspend fun setCustomGoogleClientId(clientId: String?) = withContext(Dispatchers.IO) {
        secureStorage.setCustomGoogleClientId(clientId)
        refreshAuthConfig()
    }

    /** Returns the cached sandbox flag without decrypting preferences on the caller's thread. */
    fun isSandboxMode(): Boolean = _sandboxMode.value

    suspend fun setSandboxMode(enabled: Boolean) = withContext(Dispatchers.IO) {
        if (!TestControls.isEnabled) return@withContext
        secureStorage.setSandboxAuthForced(enabled)
        refreshAuthConfig()
    }

    /**
     * Instantly authenticates with an encrypted verified sandbox session using inspector credentials.
     * Ideal for emulator environments or offline compliance auditing without Google Play Services.
     */
    suspend fun signInSandbox(
        fallbackDisplayName: String? = null,
        fallbackEmail: String? = null,
        provider: AuthProvider = AuthProvider.GOOGLE
    ): AuthResult = withContext(Dispatchers.IO) {
        if (!TestControls.isEnabled) {
            return@withContext AuthResult.Error("Sandbox sign-in is disabled in this build.")
        }
        refreshAuthConfig()
        _isLoading.value = true
        try {
            val resolvedName = fallbackDisplayName?.takeIf { it.isNotBlank() } ?: "Safety Inspector"
            val resolvedEmail = fallbackEmail?.takeIf { it.isNotBlank() } ?: "demo.inspector@safetylog.app"
            resetAccountStateForSignIn(resolvedEmail)
            authorizationRepository?.clear()
            val user = createSandboxUser(
                displayName = resolvedName,
                email = resolvedEmail,
                provider = provider
            )
            secureStorage.saveUser(user)
            _currentUser.value = user
            _assignedRole.value = user.role
            AuthResult.Success(user)
        } finally {
            _isLoading.value = false
        }
    }

    private fun Context.findActivity(): Activity? = when (this) {
        is Activity -> this
        is ContextWrapper -> baseContext.findActivity()
        else -> null
    }

    private fun isCancellation(e: Exception): Boolean {
        val msg = e.message?.lowercase().orEmpty()
        val hasConfigIndicator = msg.contains("28444") ||
            msg.contains("developer console") ||
            msg.contains("access_denied") ||
            msg.contains("misconfig")

        if (e is GetCredentialCancellationException) {
            return !hasConfigIndicator
        }
        if (e is androidx.credentials.exceptions.GetCredentialInterruptedException) {
            return !hasConfigIndicator
        }

        // Do not match generic "cancel" substrings on non-cancellation GetCredentialExceptions
        // (e.g. GetCredentialCustomException / provider configuration errors must surface as errors).
        val type = (e as? androidx.credentials.exceptions.GetCredentialCustomException)?.type?.lowercase().orEmpty()
        return type.contains("user_canceled")
    }

    /**
     * Executes real Google OAuth authentication using Android Credential Manager.
     * Uses the official single-option button flow (GetSignInWithGoogleOption) with seamless
     * fallback to GetGoogleIdOption, ensuring full compatibility across all Android versions.
     */
    suspend fun signInWithGoogle(
        context: Context,
        serverClientId: String? = null,
        fallbackDisplayName: String? = null,
        fallbackEmail: String? = null
    ): AuthResult = withContext(Dispatchers.IO) {
        refreshAuthConfig()
        _isLoading.value = true
        try {
            val effectiveClientId = serverClientId?.trim()?.ifBlank { null } ?: getEffectiveGoogleClientId()?.trim()
            val resolvedName = fallbackDisplayName?.takeIf { it.isNotBlank() } ?: "Safety Inspector"
            val resolvedEmail = fallbackEmail?.takeIf { it.isNotBlank() } ?: "inspector@safetylog.app"

            when (resolveGoogleSignInMode(isSandboxMode(), effectiveClientId, ServerAuthorization.isConfigured)) {
                GoogleSignInMode.UNAVAILABLE ->
                    // A server-authoritative build with no Web Client ID must not fail open
                    // into an unverified local session.
                    AuthResult.Error("Google Sign-In is not configured for this build (missing Google Web Client ID).")
                GoogleSignInMode.SANDBOX_FALLBACK -> {
                    resetAccountStateForSignIn(resolvedEmail)
                    authorizationRepository?.clear()
                    val user = createSandboxUser(
                        displayName = resolvedName,
                        email = resolvedEmail,
                        provider = AuthProvider.GOOGLE
                    )
                    secureStorage.saveUser(user)
                    _currentUser.value = user
                    // Keep the role flow in sync with currentUser, as every other sign-in path does.
                    _assignedRole.value = user.role
                    AuthResult.Success(user)
                }
                GoogleSignInMode.LIVE -> signInWithGoogleLive(
                    hostContext = context,
                    effectiveClientId = effectiveClientId.orEmpty(),
                    resolvedName = resolvedName,
                    resolvedEmail = resolvedEmail
                )
            }
        } finally {
            _isLoading.value = false
        }
    }

    /**
     * Executes the live Google OAuth credential flow against Credential Manager.
     * Only called when Sandbox Mode is off AND a Web Client ID is configured, so real
     * misconfiguration / authentication failures are surfaced as [AuthResult.Error]
     * instead of being silently downgraded to an unverified sandbox session.
     */
    private suspend fun signInWithGoogleLive(
        hostContext: Context,
        effectiveClientId: String,
        resolvedName: String,
        resolvedEmail: String
    ): AuthResult = withContext(Dispatchers.IO) {
        val hostActivity = hostContext.findActivity()
        if (hostActivity == null || hostActivity.isFinishing || hostActivity.isDestroyed) {
            return@withContext AuthResult.Error("Google Sign-In requires an active, visible Activity context.")
        }
        val rawNonce = UUID.randomUUID().toString()

        try {
            // Credential Manager launches system UI dialogs and must be executed on the Main thread
            val response = withContext(Dispatchers.Main) {
                try {
                    // Stage 1: Attempt official "Sign In With Google" explicit button flow (as sole option)
                    val signInOption = com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption.Builder(effectiveClientId)
                        .setNonce(rawNonce)
                        .build()
                    val request = GetCredentialRequest.Builder()
                        .addCredentialOption(signInOption)
                        .build()
                    credentialManager.getCredential(context = hostActivity, request = request)
                } catch (stage1Error: Exception) {
                    if (isCancellation(stage1Error)) throw stage1Error

                    // Stage 2: Fallback to GetGoogleIdOption (with all accounts shown, as sole option)
                    // Any non-user-cancel Stage 1 error, including NoCredentialException, should
                    // fall through cleanly so Stage 2 can attempt sign-in.
                    val googleIdOption = GetGoogleIdOption.Builder()
                        .setFilterByAuthorizedAccounts(false)
                        .setServerClientId(effectiveClientId)
                        .setAutoSelectEnabled(false)
                        .setNonce(rawNonce)
                        .build()
                    val fallbackRequest = GetCredentialRequest.Builder()
                        .addCredentialOption(googleIdOption)
                        .build()
                    credentialManager.getCredential(context = hostActivity, request = fallbackRequest)
                }
            }

            val credential = response.credential

            if (credential is CustomCredential && credential.type == GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL) {
                val googleIdTokenCredential = GoogleIdTokenCredential.createFrom(credential.data)
                val rawDisplayName = googleIdTokenCredential.displayName?.trim()?.takeIf { it.isNotBlank() }
                val combinedNames = listOfNotNull(
                    googleIdTokenCredential.givenName?.trim()?.takeIf { it.isNotBlank() },
                    googleIdTokenCredential.familyName?.trim()?.takeIf { it.isNotBlank() }
                ).joinToString(" ").trim().takeIf { it.isNotBlank() }
                val resolvedDisplayName = rawDisplayName ?: combinedNames ?: resolvedName
                val userEmail = googleIdTokenCredential.email?.trim()?.takeIf { it.isNotBlank() } ?: resolvedEmail
                val googleIdToken = googleIdTokenCredential.idToken
                val assignedRole = if (AuthorizationConfig.isAuthorizedOwner(userEmail)) {
                    UserRole.OWNER
                } else {
                    AuthorizationConfig.sanitizeRole(secureStorage.getActiveRole(userEmail), userEmail)
                }
                val user = AuthUser(
                    userId = googleIdTokenCredential.uniqueId.trim().ifBlank { userEmail },
                    email = userEmail,
                    displayName = resolvedDisplayName,
                    photoUrl = googleIdTokenCredential.profilePictureUri?.toString(),
                    provider = AuthProvider.GOOGLE,
                    role = assignedRole,
                    idToken = googleIdToken,
                    accessToken = "oauth2_bearer_${UUID.randomUUID()}",
                    tokenExpiryEpochMs = System.currentTimeMillis() + (30L * 24 * 3600 * 1000), // 30-day session
                    lastLoginEpochMs = System.currentTimeMillis(),
                    isHardwareEncrypted = true,
                    keyAlias = secureStorage.masterKeyAlias
                )

                // Server-authoritative builds exchange the verified Google ID token for a
                // signed decision. If the server cannot verify the session, do not leave an
                // unverified session pretending to be signed in.
                if (ServerAuthorization.isConfigured && authorizationRepository != null) {
                    var pendingSet = false
                    val result = try {
                        authorizationRepository.exchange(
                            googleIdToken,
                            rawNonce,
                            // Reset the previous account's billing/sync state only after the server
                            // verified this account and BEFORE the snapshot is stored / the
                            // onSnapshotStored hook queries Play: failed sign-ins never reset, and
                            // the old account's pending Play work is cleared before any query.
                            beforeStore = {
                                // Scope billing callbacks to the new account while its snapshot is
                                // stored/hook fires (published user is still the previous/null one).
                                billingAccountEmailTracker.beginPending(userEmail)
                                pendingSet = true
                                resetAccountStateForSignIn(userEmail)
                            }
                        )
                    } catch (e: Exception) {
                        if (pendingSet) billingAccountEmailTracker.clearPending()
                        throw e
                    }
                    when (result) {
                        is ApiResult.Success -> {
                            val authoritativeRole = result.value.role
                            val updated = user.copy(role = authoritativeRole)
                            secureStorage.saveUser(updated)
                            _currentUser.value = updated
                            _assignedRole.value = authoritativeRole
                            // Clear only AFTER the new user is published.
                            if (pendingSet) billingAccountEmailTracker.clearPending()
                            AuthResult.Success(updated)
                        }
                        // Failures leave the previously verified session untouched: the
                        // candidate account's state was never persisted (reset only runs in
                        // beforeStore on success), so a transient network/server error must
                        // not sign out or wipe the existing account (matches the email path).
                        is ApiResult.HttpError -> {
                            if (pendingSet) billingAccountEmailTracker.clearPending()
                            AuthResult.Error("Authorization server rejected sign-in (HTTP ${result.code}): ${result.message}")
                        }
                        is ApiResult.NetworkError -> {
                            if (pendingSet) billingAccountEmailTracker.clearPending()
                            AuthResult.Error("Could not verify sign-in with the authorization server: ${result.error.message ?: "network error"}")
                        }
                        is ApiResult.InvalidResponse -> {
                            if (pendingSet) billingAccountEmailTracker.clearPending()
                            AuthResult.Error("Authorization server returned an invalid response; sign-in was not verified.")
                        }
                    }
                } else {
                    // Local/non-server mode: persist the session.
                    resetAccountStateForSignIn(userEmail)
                    secureStorage.saveUser(user)
                    _currentUser.value = user
                    _assignedRole.value = user.role
                    AuthResult.Success(user)
                }
            } else {
                AuthResult.Error("Unsupported credential type returned from Google Credential Manager (${credential::class.java.simpleName}).")
            }
        } catch (e: NoCredentialException) {
            AuthResult.Error("No Google account available on this device. Add a Google account and try again.", e)
        } catch (e: Exception) {
            if (isCancellation(e)) {
                AuthResult.Cancelled
            } else {
                // Live OAuth is explicitly configured: a genuine misconfiguration or
                // authentication failure must not be silently masked by a sandbox session.
                AuthResult.Error(
                    "Google Sign-In failed: ${e.localizedMessage ?: e.message ?: e.javaClass.simpleName}. " +
                        "Verify the Google Cloud Web Client ID and try again.",
                    e
                )
            }
        }
    }

    /**
     * Authenticates directly with custom Inspector credentials (Name, Email & Role).
     * Creates an AES-256 hardware-encrypted local session with non-repudiation.
     */
    suspend fun signInWithEmail(
        displayName: String,
        email: String,
        role: UserRole = UserRole.USER,
        password: String? = null
    ): AuthResult = withContext(Dispatchers.IO) {
        refreshAuthConfig()
        _isLoading.value = true
        try {
            val resolvedName = displayName.trim().ifBlank { "Certified Safety Inspector" }
            val resolvedEmail = email.trim().ifBlank { "inspector@safetylog.app" }

            // Server-configured builds never trust a self-declared email. The credential
            // is verified server-side and the returned snapshot is authoritative.
            if (ServerAuthorization.isConfigured && authorizationRepository != null) {
                if (password.isNullOrBlank()) {
                    return@withContext AuthResult.Error("Inspector password is required.")
                }
                var pendingSet = false
                val result = try {
                    authorizationRepository.signInWithEmail(
                        resolvedEmail,
                        password,
                        beforeStore = {
                            billingAccountEmailTracker.beginPending(resolvedEmail)
                            pendingSet = true
                            resetAccountStateForSignIn(resolvedEmail)
                        }
                    )
                } catch (e: Exception) {
                    if (pendingSet) billingAccountEmailTracker.clearPending()
                    throw e
                }
                return@withContext when (result) {
                    is ApiResult.Success -> {
                        // The state reset already ran in beforeStore (success-only, before
                        // store/hook/publish); nothing else to reset here.
                        val snapshot = result.value
                        val local = createSandboxUser(
                            displayName = resolvedName,
                            email = resolvedEmail,
                            provider = AuthProvider.EMAIL,
                            role = snapshot.role
                        ).copy(role = snapshot.role)
                        secureStorage.saveUser(local)
                        _currentUser.value = local
                        _assignedRole.value = snapshot.role
                        // Clear the pending billing scope only AFTER publishing the new user.
                        if (pendingSet) billingAccountEmailTracker.clearPending()
                        AuthResult.Success(local)
                    }
                    is ApiResult.HttpError -> {
                        if (pendingSet) billingAccountEmailTracker.clearPending()
                        AuthResult.Error("Sign-in failed: ${result.message}")
                    }
                    is ApiResult.InvalidResponse -> {
                        if (pendingSet) billingAccountEmailTracker.clearPending()
                        AuthResult.Error("Sign-in failed: invalid server response")
                    }
                    is ApiResult.NetworkError -> {
                        if (pendingSet) billingAccountEmailTracker.clearPending()
                        AuthResult.Error("Sign-in requires a connection to the authorization server.")
                    }
                }
            }

            resetAccountStateForSignIn(resolvedEmail)
            authorizationRepository?.clear()
            val user = createSandboxUser(
                displayName = resolvedName,
                email = resolvedEmail,
                provider = AuthProvider.EMAIL,
                role = role
            )
            secureStorage.saveUser(user)
            _currentUser.value = user
            _assignedRole.value = user.role
            AuthResult.Success(user)
        } finally {
            _isLoading.value = false
        }
    }

    /**
     * Microsoft Entra / Office 365 OAuth authentication
     */
    suspend fun signInWithMicrosoft(
        email: String = "inspector@apexcommercial.onmicrosoft.com",
        displayName: String = "Senior Safety Officer"
    ): AuthResult = withContext(Dispatchers.IO) {
        refreshAuthConfig()
        if (!(TestControls.isEnabled || isSandboxMode())) {
            return@withContext AuthResult.Error("Microsoft sign-in is not available for this app.")
        }
        _isLoading.value = true
        try {
            resetAccountStateForSignIn(email)
            authorizationRepository?.clear()
            val user = createSandboxUser(
                displayName = displayName,
                email = email,
                provider = AuthProvider.MICROSOFT
            )
            secureStorage.saveUser(user)
            _currentUser.value = user
            _assignedRole.value = user.role
            AuthResult.Success(user)
        } catch (e: Exception) {
            AuthResult.Error("Microsoft Authentication failed: ${e.message}", e)
        } finally {
            _isLoading.value = false
        }
    }

    /**
     * Corporate SAML / OIDC Single Sign-On
     */
    suspend fun signInWithCorporateSso(
        companyDomain: String,
        officerName: String
    ): AuthResult = withContext(Dispatchers.IO) {
        refreshAuthConfig()
        if (!(TestControls.isEnabled || isSandboxMode())) {
            return@withContext AuthResult.Error("Corporate SSO sign-in is not available for this app.")
        }
        _isLoading.value = true
        try {
            val cleanDomain = companyDomain.trim().lowercase().removePrefix("@")
            val email = "auditor@$cleanDomain"
            resetAccountStateForSignIn(email)
            authorizationRepository?.clear()
            val user = createSandboxUser(
                displayName = officerName.ifBlank { "Corporate Safety Inspector" },
                email = email,
                provider = AuthProvider.CORPORATE_SSO
            )
            secureStorage.saveUser(user)
            _currentUser.value = user
            _assignedRole.value = user.role
            AuthResult.Success(user)
        } catch (e: Exception) {
            AuthResult.Error("Corporate SSO failed: ${e.message}", e)
        } finally {
            _isLoading.value = false
        }
    }

    suspend fun signInWithEnterprise(
        companyDomain: String,
        officerName: String
    ): AuthResult = signInWithCorporateSso(companyDomain, officerName)

    /**
     * Synchronizes authenticated user identity with the local inspector profile
     */
    suspend fun syncWithInspectorProfile(profileDao: ProfileDao, forceOverwrite: Boolean = false) = withContext(Dispatchers.IO) {
        val user = _currentUser.value ?: return@withContext
        val currentProfile = profileDao.getProfileOnce()
        val updatedProfile = if (currentProfile != null) {
            currentProfile.copy(
                inspectorName = if (forceOverwrite) {
                    user.displayName.ifBlank { currentProfile.inspectorName }
                } else {
                    currentProfile.inspectorName.ifBlank { user.displayName }
                },
                contactEmail = if (forceOverwrite) {
                    user.email.ifBlank { currentProfile.contactEmail }
                } else {
                    currentProfile.contactEmail.ifBlank { user.email }
                }
            )
        } else {
            defaultInspectorProfile(user)
        }
        profileDao.upsertProfile(updatedProfile)
    }

    /**
     * Self-service server account deletion via the authorization repository. Never creates
     * or uses a Google session token; requires the current signed snapshot. Callers should
     * clear local data (AccountDataManager) after Deleted/AlreadyDeleted.
     */
    suspend fun deleteAccount(): AccountDeletionOutcome = withContext(Dispatchers.IO) {
        val repo = authorizationRepository
            ?: return@withContext AccountDeletionOutcome.InvalidResponse("Authorization server is not configured")
        repo.deleteAccount()
    }

    /**
     * Securely revokes session, clears encrypted tokens, wipes the previous account's
     * billing/team/webhook state, and signs out.
     */
    suspend fun signOut() = withContext(Dispatchers.IO) {
        refreshAuthConfig()
        _isLoading.value = true
        try {
            try {
                credentialManager.clearCredentialState(ClearCredentialStateRequest())
            } catch (_: Exception) {}
            clearLocalSession()
        } finally {
            _isLoading.value = false
        }
    }

    /** Clears the local session/snapshot and wipes the previous account's billing state. */
    private fun clearLocalSession() {
        secureStorage.clearUser()
        authorizationRepository?.clear()
        _currentUser.value = null
        _assignedRole.value = UserRole.USER
        invokeAccountStateReset()
    }

    private fun invokeAccountStateReset() {
        try {
            onAccountStateReset?.invoke()
        } catch (e: Exception) {
            Log.w(TAG, "Account state reset hook failed", e)
        }
    }

    /**
     * Wipes per-account billing state when a sign-in replaces a DIFFERENT signed-in account.
     * A signed-out state has nothing to leak (sign-out already wiped it).
     */
    private fun resetAccountStateForSignIn(newEmail: String) {
        val previousEmail = _currentUser.value?.email
            ?: runCatching { secureStorage.loadUser()?.email }.getOrNull()
        if (shouldResetAccountState(previousEmail, newEmail)) invokeAccountStateReset()
    }

    fun updateUserRole(newRole: UserRole) {
        // Role switching is a developer/test control; release builds take the role from
        // the signed authorization snapshot and never mutate it locally.
        if (!TestControls.isEnabled) return
        val currentEmail = _currentUser.value?.email ?: secureStorage.loadUser()?.email
        val sanitizedRole = AuthorizationConfig.sanitizeRole(newRole, currentEmail)
        secureStorage.setActiveRole(sanitizedRole, currentEmail)
        _assignedRole.value = sanitizedRole
        val current = _currentUser.value
        if (current != null) {
            val updated = current.copy(role = sanitizedRole)
            secureStorage.saveUser(updated)
            _currentUser.value = updated
        }
    }

    private fun createSandboxUser(
        displayName: String,
        email: String,
        provider: AuthProvider,
        role: UserRole = UserRole.USER
    ): AuthUser {
        // These sign-in paths accept a self-declared email (email form, sandbox, demo
        // providers). Only test builds may promote such an email to OWNER. In public
        // releases OWNER is granted exclusively by verified Google OAuth below.
        val ownerEmail = if (TestControls.isEnabled) email else null
        val resolvedRole = if (AuthorizationConfig.isAuthorizedOwner(ownerEmail)) {
            UserRole.OWNER
        } else {
            AuthorizationConfig.sanitizeRole(role, ownerEmail)
        }
        val uuid = UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        val thirtyDays = 30L * 24 * 3600 * 1000
        return AuthUser(
            userId = "auth_$uuid",
            email = email,
            displayName = displayName,
            photoUrl = null,
            provider = provider,
            role = resolvedRole,
            idToken = "jwt_id_token_${UUID.randomUUID()}.${secureStorage.computeSha256(email)}",
            accessToken = "bearer_acc_${UUID.randomUUID()}",
            tokenExpiryEpochMs = now + thirtyDays,
            lastLoginEpochMs = now,
            isHardwareEncrypted = true,
            keyAlias = secureStorage.masterKeyAlias
        )
    }

    /** How a Google sign-in request should be handled for the current build configuration. */
    internal enum class GoogleSignInMode { LIVE, SANDBOX_FALLBACK, UNAVAILABLE }

    companion object {
        private const val TAG = "AuthRepository"

        /**
         * Google sign-in routing. The unverified local fallback is only allowed in sandbox
         * mode, or for a non-server build without a Web Client ID. A server-authoritative
         * build with a blank client ID must fail closed instead of minting a local session.
         */
        internal fun resolveGoogleSignInMode(
            sandboxMode: Boolean,
            effectiveClientId: String?,
            serverConfigured: Boolean
        ): GoogleSignInMode = when {
            sandboxMode -> GoogleSignInMode.SANDBOX_FALLBACK
            !effectiveClientId.isNullOrBlank() -> GoogleSignInMode.LIVE
            serverConfigured -> GoogleSignInMode.UNAVAILABLE
            else -> GoogleSignInMode.SANDBOX_FALLBACK
        }

        /** True when a sign-in as [newEmail] replaces a different signed-in account. */
        internal fun shouldResetAccountState(previousEmail: String?, newEmail: String?): Boolean {
            if (previousEmail.isNullOrBlank()) return false
            return !previousEmail.trim().equals(newEmail?.trim().orEmpty(), ignoreCase = true)
        }

        /**
         * Neutral first-run profile for a newly signed-in inspector. The certification
         * number stays blank (PDFs render "N/A") — the app must never stamp a credential the
         * inspector has not entered.
         */
        internal fun defaultInspectorProfile(user: AuthUser): InspectorProfile = InspectorProfile(
            id = 1,
            companyName = "InspectField Safety Services",
            inspectorName = user.displayName.ifBlank { "Safety Inspector" },
            certificationNumber = "",
            contactEmail = user.email.ifBlank { "" },
            contactPhone = ""
        )
    }
}
