package com.safetylog.app

import android.app.Application
import android.util.Log
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import com.safetylog.app.data.BillingRepository
import com.safetylog.app.data.SafetyLogDatabase
import com.safetylog.app.domain.EntitlementManager
import com.safetylog.app.util.InspectionPdfGenerator
import com.safetylog.app.util.PurchaseVerificationAction
import com.safetylog.app.util.PurchaseVerificationPolicy

class SafetyLogApp : Application() {

    val database by lazy { SafetyLogDatabase.getDatabase(this) }
    val entitlementManager by lazy {
        EntitlementManager(database.equipmentDao(), com.safetylog.app.domain.PrefsFreeQuotaStore(this))
    }
    val billingRepository: BillingRepository by lazy {
        BillingRepository(
            context = this,
            secureStorage = secureTokenStorage,
            // Hooks are supplied at construction time so a Play purchase callback can never
            // find them unset. Every recognised Play purchase is verified server-side before
            // the authoritative snapshot reflects the paid entitlement.
            onPurchaseVerified = { productId, purchaseToken ->
                appScope.launch { verifyPlayPurchase(productId, purchaseToken) }
            },
            // Every Play checkout carries the signed-in account id (Play requires it to
            // belong to the purchasing Google account); applied centrally in launchBillingFlow.
            obfuscatedAccountIdProvider = {
                // Prefer the sign-in candidate email while a sign-in is being validated so
                // Play callbacks fired from onSnapshotStored before the user is published are
                // scoped to the new account, not the previous/null ("anon") user.
                authRepository.currentBillingAccountEmail()?.let(BillingRepository::obfuscatedAccountId)
            }
        )
    }
    val pdfGenerator by lazy { InspectionPdfGenerator(this) }
    val secureTokenStorage by lazy { com.safetylog.app.data.auth.SecureTokenStorage(this) }
    val authorizationRepository by lazy {
        com.safetylog.app.data.auth.AuthorizationRepository(
            api = com.safetylog.app.data.auth.AuthorizationApi(
                com.safetylog.app.data.auth.HttpAuthorizationTransport(
                    com.safetylog.app.util.ServerAuthorization.BASE_URL
                )
            ),
            secureStorage = secureTokenStorage
        )
    }
    val authRepository: com.safetylog.app.data.auth.AuthRepository by lazy {
        com.safetylog.app.data.auth.AuthRepository(this, secureTokenStorage, authorizationRepository).also { repo ->
            // Sign-out and account switches must not leave the previous account's billing
            // entitlement, team roster, company webhook config or sync data (endpoint, outbox,
            // dedicated sync token) on the device. Wired here so every sign-out path
            // (Dashboard/Profile/Auth/Settings ViewModels) is covered.
            repo.onAccountStateReset = {
                billingRepository.resetAccountState()
                try {
                    com.safetylog.app.data.sync.SyncAccountState.clearAll(this@SafetyLogApp)
                    secureTokenStorage.setSyncToken(null)
                } catch (e: Exception) {
                    Log.w("SafetyLogApp", "Failed to clear per-account sync state", e)
                }
            }
        }
    }
    val teamSyncEngine by lazy {
        com.safetylog.app.data.sync.TeamSyncEngine(
            context = this,
            equipmentDao = database.equipmentDao(),
            inspectionDao = database.inspectionDao(),
            secureStorage = secureTokenStorage,
            database = database,
            profileDao = database.profileDao(),
            reminderManager = reminderManager,
            entitlementManager = entitlementManager,
            isProEntitlement = {
                val authz = authorizationRepository
                com.safetylog.app.data.auth.AuthorizationPolicy.isProEntitlement(
                    serverConfigured = com.safetylog.app.util.ServerAuthorization.isConfigured,
                    snapshot = authz.snapshot.value,
                    localIsPro = billingRepository.isProUser.value,
                    sessionRejected = authz.sessionRejected.value
                )
            },
            canImportNewAssets = {
                val authz = authorizationRepository
                val serverConfigured = com.safetylog.app.util.ServerAuthorization.isConfigured
                val sessionRejected = authz.sessionRejected.value
                val user = authRepository.currentUser.value
                if (serverConfigured && (sessionRejected || user == null)) {
                    // Server-configured release: a rejected session or signed-out state must
                    // never authorize asset imports (fail closed, defense in depth).
                    false
                } else {
                    val snapshot = authz.snapshot.value
                    val snapshotRole = com.safetylog.app.data.auth.AuthorizationPolicy.cachedAuthoritativeSnapshot(
                        serverConfigured = serverConfigured,
                        snapshot = snapshot
                    )?.role
                    val role = com.safetylog.app.data.auth.AuthorizationPolicy.resolveAuthoritativeRole(
                        testControlsEnabled = com.safetylog.app.util.TestControls.isEnabled,
                        serverConfigured = serverConfigured,
                        sessionRejected = sessionRejected,
                        authoritativeSnapshotRole = snapshotRole,
                        authEmail = user?.email,
                        authProvider = user?.provider,
                        localRole = user?.role ?: com.safetylog.app.data.auth.UserRole.USER
                    )
                    val tierStatus = com.safetylog.app.data.auth.AuthorizationPolicy.paywallTierStatus(
                        serverConfigured = serverConfigured,
                        snapshot = snapshot,
                        sessionRejected = sessionRejected,
                        localTier = billingRepository.currentTier.value,
                        localEffectiveTier = billingRepository.effectiveTier.value,
                        localPaymentStatus = billingRepository.paymentStatus.value
                    )
                    com.safetylog.app.data.auth.AuthorizationPolicy.canManageAssetsOnTier(
                        role, tierStatus.tier, tierStatus.effectiveTier
                    )
                }
            }
        )
    }
    val inspectionMediaCleanup by lazy { com.safetylog.app.data.InspectionMediaCleanup(this) }
    val accountDataManager by lazy {
        com.safetylog.app.data.AccountDataManager(
            context = this,
            database = database,
            authRepository = authRepository,
            reminderManager = reminderManager,
            secureTokenStorage = secureTokenStorage,
            onQuotaStoreCleared = { entitlementManager.notifyQuotaStoreChanged() }
        )
    }
    private val appScope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, throwable ->
            Log.e("SafetyLogApp", "Uncaught coroutine exception", throwable)
        }
    )

    /**
     * Application-lifetime scope for work that must outlive a screen/ViewModel (e.g.
     * post-save webhook dispatch and cloud backup run after auto-navigation pops the form).
     */
    val applicationScope: CoroutineScope get() = appScope

    val reminderManager by lazy { com.safetylog.app.data.reminder.InspectionReminderManager(this) }
    val networkMonitor by lazy { com.safetylog.app.util.NetworkMonitor(this) }

    /**
     * Startup readiness gate: [startupReady] becomes true only after sequential startup
     * finished on the IO coroutine (vault init, cached snapshot restored, auto-refresh
     * started, heavy repositories constructed so no Keystore decrypt runs on main). A
     * timeout/failure sets [startupFailed] and the UI shows a retry screen.
     */
    private val startupGate = com.safetylog.app.util.StartupGate(STARTUP_TIMEOUT_MS)
    val startupReady: StateFlow<Boolean> = startupGate.ready
    val startupFailed: StateFlow<Boolean> = startupGate.failed

    private val startupLock = Any()
    private var startupJob: kotlinx.coroutines.Job? = null
    private var startupHooksWired = false

    /** Retry entry point for the startup error screen: starts a fresh attempt (cancels any old one). */
    fun retryStartup() {
        val attempt = startupGate.startAttempt() ?: return
        launchStartupAttempt(attempt)
    }

    private fun launchStartupAttempt(attempt: Long) {
        synchronized(startupLock) {
            // A superseded attempt's job is cancelled; its completion/timeout are ignored by
            // the gate's attempt token even if a blocking call delays cancellation.
            startupJob?.cancel()
            startupGate.startWatchdog(appScope, attempt) {
                Log.e(
                    "SafetyLogApp",
                    "Startup did not finish within ${STARTUP_TIMEOUT_MS}ms (attempt $attempt); showing retry/error screen"
                )
            }
            startupJob = appScope.launch {
                try {
                    if (!startupGate.isCurrentAttempt(attempt)) return@launch
                    // Construct every heavy repository HERE on IO (fixed order: the cached
                    // server decision is restored before billing is built). The UI holds
                    // behind startupReady until this completes, so the main thread never
                    // triggers a lazy Keystore decrypt/Play query composing the nav graph.
                    val storage = secureTokenStorage
                    storage.initVault()
                    if (!startupGate.isCurrentAttempt(attempt)) return@launch
                    val authz = authorizationRepository
                    authz.restoreCachedSnapshot()
                    authz.startAutoRefresh(appScope)
                    if (!startupGate.isCurrentAttempt(attempt)) return@launch
                    // Load the persisted account identity BEFORE billing exists / Play is
                    // queried: purchase rejection records and verification are account-scoped
                    // (obfuscated account id from authRepository), and querying before the
                    // async restore finished would key rejections under "anon".
                    val auth = authRepository
                    auth.awaitInitialUserLoad()
                    if (!startupGate.isCurrentAttempt(attempt)) return@launch
                    val billing = billingRepository
                    wireStartupHooksOnce(billing, authz)
                    if (!startupGate.isCurrentAttempt(attempt)) return@launch
                    billing.queryPurchases()
                    // Remaining lazy components are also initialized off the main thread.
                    database
                    entitlementManager
                    teamSyncEngine
                    reminderManager
                    networkMonitor
                    pdfGenerator
                    inspectionMediaCleanup
                    accountDataManager
                    if (!startupGate.isCurrentAttempt(attempt)) return@launch
                    // Retry queued failed inspection dispatches and pending cloud backups now
                    // that the account config is decrypted and validated for this account.
                    val config = billing.companyOAuthConfig.value
                    if (config.webhookAutoDispatch && config.webhookUrl.isNotBlank()) {
                        try {
                            teamSyncEngine.retryOutboxDispatches(config)
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            // Queued entries stay for the next save/start.
                        }
                    }
                    try {
                        teamSyncEngine.retryPendingBackupIfAny()
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // Pending backup stays queued for the next start/save.
                    }
                    if (!startupGate.isCurrentAttempt(attempt)) return@launch
                    startupGate.markReady(attempt)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Never release the UI with unbuilt dependencies: surface the retry screen.
                    Log.e("SafetyLogApp", "Startup initialization failed", e)
                    startupGate.markFailed(attempt)
                }
            }
        }
    }

    /** Wires the Play/snapshot hooks exactly once across startup attempts. */
    private fun wireStartupHooksOnce(
        billing: BillingRepository,
        authz: com.safetylog.app.data.auth.AuthorizationRepository
    ) {
        synchronized(startupLock) {
            if (startupHooksWired) return
            startupHooksWired = true
            billing.onAcknowledgementRetryNeeded = { token, delayMs ->
                scheduleAcknowledgementRetry(token, delayMs)
            }
            authz.onSnapshotStored = { onSnapshotStored() }
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this

        // Initialize Notification Channels for Inspection Reminders
        com.safetylog.app.data.reminder.InspectionReminderManager.initNotificationChannel(this)

        // Install the crash vault before any background work starts so startup failures
        // are recorded. Theme init stays on the main thread (it only reads prefs).
        com.safetylog.app.util.CrashLogVault.install(this, secureTokenStorage)
        com.safetylog.app.util.CrashLogVault.cleanupDiagnosticExports(this)
        com.safetylog.app.ui.theme.ThemeManager.init(this)

        // Vault init, snapshot restore, heavy repository construction and the bounded
        // outbox/backup retry all run sequentially on IO; the UI stays on the loading splash
        // until they finish, or shows a retry screen if startup fails/times out (never
        // composes the nav graph with unbuilt lazy repos).
        startupGate.startAttempt()?.let { launchStartupAttempt(it) }

        // NOTE: No mock or seed data is automatically created by default.
        // Mock data is only generated when an Owner-Admin explicitly enables Test View.
    }

    /**
     * Called after [authorizationRepository] stores a new signed snapshot. Play is only
     * re-queried when a purchase verification was actually waiting on a snapshot (it could
     * not run because none was cached, e.g. the payer signed in after buying), so routine
     * auto-refresh snapshots never trigger repeated purchase verification. The waiting
     * tokens are only consumed once the Play query actually answers OK
     * ([com.safetylog.app.data.BillingRepository.onQueryPurchasesResponse]), so a
     * disconnected/outage query leaves the work armed for the next snapshot or retry.
     */
    private fun onSnapshotStored() {
        if (billingRepository.hasSnapshotDependentWork()) {
            billingRepository.queryPurchases()
        }
    }

    /** Runs a bounded Play acknowledgement retry on the application scope. */
    private fun scheduleAcknowledgementRetry(purchaseToken: String, delayMs: Long) {
        appScope.launch {
            delay(delayMs)
            billingRepository.retryPendingAcknowledgement(purchaseToken)
        }
    }

    /**
     * Verifies a Play purchase with the authorization server. Only an authoritative server
     * rejection reverts the local grant and leaves the purchase unacknowledged (Play then
     * auto-refunds it); an accepted or inconclusive answer acknowledges the purchase so the
     * payer keeps it. An inconclusive verdict (server down, 401/429, malformed answer, no
     * snapshot yet) is retried in-process with the repository's bounded retry schedule so
     * the authoritative snapshot does not stay FREE for the rest of the process. In
     * debug/local builds the purchase was already acknowledged, so
     * [BillingRepository.acknowledgePendingPurchase] is a no-op (see [PurchaseVerificationPolicy]).
     */
    private suspend fun verifyPlayPurchase(productId: String, purchaseToken: String) {
        val startingScope = billingRepository.currentVerificationScope()
        val result = try {
            authorizationRepository.verifyPurchase(purchaseToken, productId)
        } catch (e: Exception) {
            // No server decision was reached, so the Play-backed local grant stands and
            // the purchase must still be acknowledged or Play would refund it. Retry later.
            Log.e("SafetyLogApp", "Purchase verification could not run; keeping local grant", e)
            billingRepository.acknowledgePendingPurchase(purchaseToken)
            scheduleVerificationRetry(productId, purchaseToken)
            return
        }
        // The account switched or signed out while the request was in flight: discard the
        // verdict (never record a rejection / verify / acknowledge under a different account)
        // and release the in-flight claim so the purchase is re-verified for the right account.
        if (!billingRepository.isVerificationScopeCurrent(startingScope)) {
            Log.w(
                "SafetyLogApp",
                "Account scope changed while verifying purchase; discarding verdict without recording it"
            )
            billingRepository.releaseVerificationRequest(purchaseToken)
            return
        }
        when (PurchaseVerificationPolicy.decide(result)) {
            PurchaseVerificationAction.VERIFIED -> {
                // Records the server verdict, releases the in-flight verification claim and
                // clears the retry budget, then acknowledges the deferred Play purchase.
                billingRepository.markPurchaseVerified(purchaseToken)
                billingRepository.acknowledgePendingPurchase(purchaseToken)
            }
            PurchaseVerificationAction.REVERT_LOCAL_GRANT -> {
                Log.w(
                    "SafetyLogApp",
                    "Authorization server rejected purchase verification (${PurchaseVerificationPolicy.reason(result)}); reverting local grant and leaving the purchase unacknowledged"
                )
                // Records the token (Play's redelivery of the still-unacknowledged purchase
                // must not re-apply the grant) and rolls back only the local grant this
                // purchase produced.
                billingRepository.recordVerificationRejection(purchaseToken, productId)
            }
            PurchaseVerificationAction.KEEP_LOCAL_GRANT -> {
                if (PurchaseVerificationPolicy.isMissingSnapshot(result)) {
                    // The cached snapshot was not restored (or the payer is signed out):
                    // no server verdict was reached, so do not acknowledge and do not mark
                    // verified — remember the token so the next stored snapshot re-queries
                    // Play for it, and retry on the bounded schedule while the snapshot is
                    // still missing.
                    billingRepository.markVerificationMissingSnapshot(purchaseToken)
                    scheduleVerificationRetry(productId, purchaseToken)
                    Log.w(
                        "SafetyLogApp",
                        "Purchase verification skipped (${PurchaseVerificationPolicy.reason(result)}); leaving purchase pending"
                    )
                    return
                }
                Log.w(
                    "SafetyLogApp",
                    "Purchase verification inconclusive (${PurchaseVerificationPolicy.reason(result)}); keeping local grant and marking for re-verification on the next snapshot"
                )
                billingRepository.acknowledgePendingPurchase(purchaseToken)
                // scheduleVerificationRetry also records the token as needing re-verification,
                // so the next stored snapshot re-queries Play even though the purchase was
                // acknowledged here.
                scheduleVerificationRetry(productId, purchaseToken)
            }
        }
    }

    /**
     * Schedules a bounded in-process re-verification after an inconclusive verdict. The
     * repository owns the retry budget (attempt counter + next-due time), so a permanently
     * inconclusive server cannot loop forever.
     */
    private fun scheduleVerificationRetry(productId: String, purchaseToken: String) {
        val delayMs = billingRepository.scheduleVerificationRetry(purchaseToken) ?: return
        appScope.launch {
            delay(delayMs)
            if (billingRepository.beginVerificationRetry(purchaseToken)) {
                verifyPlayPurchase(productId, purchaseToken)
            }
        }
    }

    companion object {
        /** Startup watchdog timeout: past this the UI gate opens with whatever state exists. */
        internal const val STARTUP_TIMEOUT_MS = 15_000L

        lateinit var instance: SafetyLogApp
            private set
    }
}
