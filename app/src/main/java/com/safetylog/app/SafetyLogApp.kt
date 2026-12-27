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
    val billingRepository by lazy { BillingRepository(this, secureTokenStorage) }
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

        // BillingRepository's init already opened the Play connection and started
        // queryPurchases, so its hooks are wired in their own block with no suspension
        // point ahead of them — an early purchase callback must not find them unset.
        appScope.launch {
            // Every acknowledged Play purchase is verified server-side before the
            // authoritative snapshot is updated with the paid entitlement.
            billingRepository.onPurchaseVerified = { productId, purchaseToken ->
                appScope.launch { verifyPlayPurchase(productId, purchaseToken) }
            }
            // Every Play checkout carries the signed-in account id (Play requires it to
            // belong to the purchasing Google account); applied centrally in launchBillingFlow.
            billingRepository.obfuscatedAccountIdProvider = {
                authRepository.currentUser.value?.email?.let(BillingRepository::obfuscatedAccountId)
            }
        }

        // Cached snapshot restore and ad SDK init touch Keystore/Play Services, so they
        // run off the main thread.
        appScope.launch {
            // Restore (and verify) any cached server-signed authorization decision.
            authorizationRepository.restoreCachedSnapshot()
            authorizationRepository.startAutoRefresh(appScope)

            // Paid tiers never load ads: a local paid/ad-free tier OR a cached
            // server-provisioned paid tier suppresses the ad SDK. Read after the restore
            // above so a server-provisioned tier is known; an expired cached snapshot is
            // still treated as paid (auto-refresh renews or drops it shortly).
            val serverTierIsAdFree = authorizationRepository.snapshot.value?.effectiveTier?.isAdFree == true
            if (!billingRepository.isAdFree.value && !serverTierIsAdFree) {
                try {
                    com.google.android.gms.ads.MobileAds.initialize(this@SafetyLogApp) {}
                } catch (_: Exception) {
                }
            }
        }

        // NOTE: No mock or seed data is automatically created by default.
        // Mock data is only generated when an Owner-Admin explicitly enables Test View.
    }

    /**
     * Verifies an acknowledged Play purchase with the authorization server. Only an explicit
     * server rejection reverts the local grant; an unreachable or inconclusive server keeps
     * it, because a signed-out payer has no snapshot to verify with and the signed snapshot
     * governs the tier whenever one is present (see [PurchaseVerificationPolicy]).
     */
    private suspend fun verifyPlayPurchase(productId: String, purchaseToken: String) {
        val result = try {
            authorizationRepository.verifyPurchase(purchaseToken, productId)
        } catch (e: Exception) {
            // No server decision was reached, so the Play-backed local grant stands.
            Log.e("SafetyLogApp", "Purchase verification could not run; keeping local grant", e)
            return
        }
        when (PurchaseVerificationPolicy.decide(result)) {
            PurchaseVerificationAction.VERIFIED -> Unit
            PurchaseVerificationAction.REVERT_LOCAL_GRANT -> {
                Log.w(
                    "SafetyLogApp",
                    "Authorization server rejected purchase verification (${PurchaseVerificationPolicy.reason(result)}); reverting local grant"
                )
                billingRepository.revertUnverifiedPurchase()
            }
            PurchaseVerificationAction.KEEP_LOCAL_GRANT -> {
                Log.w(
                    "SafetyLogApp",
                    "Purchase verification inconclusive (${PurchaseVerificationPolicy.reason(result)}); keeping local grant"
                )
            }
        }
    }

    companion object {
        lateinit var instance: SafetyLogApp
            private set
    }
}
