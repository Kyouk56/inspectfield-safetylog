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
    val entitlementManager by lazy { EntitlementManager(database.inspectionDao()) }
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
                authRepository.currentUser.value?.email?.let(BillingRepository::obfuscatedAccountId)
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
            // entitlement, team roster or company webhook config on the device. Wired here
            // so every sign-out path (Dashboard/Profile/Auth/Settings ViewModels) is covered.
            repo.onAccountStateReset = { billingRepository.resetAccountState() }
        }
    }
    val teamSyncEngine by lazy {
        com.safetylog.app.data.sync.TeamSyncEngine(
            context = this,
            equipmentDao = database.equipmentDao(),
            inspectionDao = database.inspectionDao(),
            secureStorage = secureTokenStorage
        )
    }
    private val appScope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, throwable ->
            Log.e("SafetyLogApp", "Uncaught coroutine exception", throwable)
        }
    )

    val reminderManager by lazy { com.safetylog.app.data.reminder.InspectionReminderManager(this) }
    val networkMonitor by lazy { com.safetylog.app.util.NetworkMonitor(this) }

    /**
     * Startup readiness gate: true once sequential startup finished on the IO coroutine
     * (cached snapshot restored, auto-refresh started, [billingRepository] constructed —
     * its Keystore decrypts run there, never on main) or once the watchdog released the
     * gate after [STARTUP_TIMEOUT_MS]. The UI waits for this before touching app-scoped
     * lazy state so no composable can race the initializer.
     */
    private val startupGate = com.safetylog.app.util.StartupGate(STARTUP_TIMEOUT_MS)
    val startupReady: StateFlow<Boolean> = startupGate.ready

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

        // Initialize On-Device Hardware Keystore Vault & AES-256 Cipher by default for every individual user
        // Deferred off the main thread so StrongBox/Keystore generation never blocks app startup
        appScope.launch { secureTokenStorage.initVault() }

        // Cached snapshot restore and billing construction both touch Keystore/prefs, so
        // they run sequentially off the main thread — and in a fixed order: the cached
        // server-signed authorization decision is restored before the billing repository is
        // constructed, because its Play connection callback runs queryPurchases and a
        // purchase verified before the snapshot exists would have no snapshot to
        // authenticate with. Construction decrypts the Keystore-backed webhook secret /
        // roster synchronously here (in this background coroutine, never on main). The UI
        // is held behind startupReady until this finishes, so the lazy billingRepository is
        // already initialized on IO when the first composable touches it.
        // Watchdog: a wedged Keystore/TEE call or hung billing init must not leave the app on
        // the loading screen forever, so the gate opens after the timeout with partial state.
        startupGate.startWatchdog(appScope) {
            Log.e(
                "SafetyLogApp",
                "Startup did not finish within ${STARTUP_TIMEOUT_MS}ms; releasing UI gate with partial state"
            )
        }

        appScope.launch {
            try {
                authorizationRepository.restoreCachedSnapshot()
                authorizationRepository.startAutoRefresh(appScope)
                val billing = billingRepository
                // Play acknowledgement failures schedule a bounded re-ack on this scope.
                billing.onAcknowledgementRetryNeeded = { token, delayMs ->
                    scheduleAcknowledgementRetry(token, delayMs)
                }
                // A verified purchase that could not be verified yet because no signed
                // snapshot was restored (or the payer signed in later) is retried as soon
                // as a snapshot is stored, instead of waiting for the next process start.
                authorizationRepository.onSnapshotStored = { onSnapshotStored() }
                // Re-run the query once the snapshot is restored: if a Play purchase was
                // delivered before the restore finished, verification found no snapshot and
                // left it pending (unacknowledged) instead of acknowledging it — this query
                // re-delivers and verifies it against the restored snapshot.
                billing.queryPurchases()
                // The ads SDK is NOT initialized here: SafetyBannerAd initializes it lazily the
                // first time a banner composes for a non-ad-free user, so paid tiers never
                // initialize it and a subscription lapse still gets working ads.
            } catch (e: Exception) {
                // Never leave the UI stuck behind the readiness gate: log and let the rest of
                // the app run with whatever state is available.
                Log.e("SafetyLogApp", "Startup initialization failed; continuing with partial state", e)
            } finally {
                startupGate.markReady()
            }
        }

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
