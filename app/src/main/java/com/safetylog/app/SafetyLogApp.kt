package com.safetylog.app

import android.app.Application
import android.util.Log
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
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
    val billingRepository by lazy {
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
    val authRepository by lazy {
        com.safetylog.app.data.auth.AuthRepository(this, secureTokenStorage, authorizationRepository)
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

        // Build the billing repository off the main thread: construction opens the Play
        // connection (its setup callback runs queryPurchases) and reads prefs, and any
        // Keystore-encrypted value is decrypted on the repository's own background
        // coroutine, so startup never blocks the main thread on Android Keystore.
        appScope.launch { billingRepository }

        // Cached snapshot restore touches Keystore, so it runs off the main thread.
        appScope.launch {
            // Restore (and verify) any cached server-signed authorization decision.
            authorizationRepository.restoreCachedSnapshot()
            authorizationRepository.startAutoRefresh(appScope)
            // The ads SDK is NOT initialized here: SafetyBannerAd initializes it lazily the
            // first time a banner composes for a non-ad-free user, so paid tiers never
            // initialize it and a subscription lapse still gets working ads.
        }

        // NOTE: No mock or seed data is automatically created by default.
        // Mock data is only generated when an Owner-Admin explicitly enables Test View.
    }

    /**
     * Verifies a Play purchase with the authorization server. Only an authoritative server
     * rejection reverts the local grant and leaves the purchase unacknowledged (Play then
     * auto-refunds it); an accepted or inconclusive answer acknowledges the purchase so the
     * payer keeps it. In debug/local builds the purchase was already acknowledged, so
     * [BillingRepository.acknowledgePendingPurchase] is a no-op (see [PurchaseVerificationPolicy]).
     */
    private suspend fun verifyPlayPurchase(productId: String, purchaseToken: String) {
        val result = try {
            authorizationRepository.verifyPurchase(purchaseToken, productId)
        } catch (e: Exception) {
            // No server decision was reached, so the Play-backed local grant stands and
            // the purchase must still be acknowledged or Play would refund it.
            Log.e("SafetyLogApp", "Purchase verification could not run; keeping local grant", e)
            billingRepository.acknowledgePendingPurchase(purchaseToken)
            return
        }
        when (PurchaseVerificationPolicy.decide(result)) {
            PurchaseVerificationAction.VERIFIED -> billingRepository.acknowledgePendingPurchase(purchaseToken)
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
                Log.w(
                    "SafetyLogApp",
                    "Purchase verification inconclusive (${PurchaseVerificationPolicy.reason(result)}); keeping local grant"
                )
                billingRepository.acknowledgePendingPurchase(purchaseToken)
            }
        }
    }

    companion object {
        lateinit var instance: SafetyLogApp
            private set
    }
}
