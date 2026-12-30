package com.safetylog.app.data

import android.app.Activity
import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import com.android.billingclient.api.*
import com.safetylog.app.BuildConfig
import com.safetylog.app.util.ServerAuthorization
import com.safetylog.app.util.TestControls
import com.safetylog.app.data.auth.CompanyOAuthProvider
import com.safetylog.app.data.auth.CompanyOAuthConfig
import com.safetylog.app.data.auth.SecureTokenStorage
import com.safetylog.app.data.auth.PaymentStatus
import com.safetylog.app.data.auth.SubscriptionTier
import com.safetylog.app.data.auth.TeamMember
import com.safetylog.app.data.auth.UserRole
import com.safetylog.app.data.sync.SyncAccountState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * How a recognised Play purchase's acknowledgement is handled:
 *  - [ACKNOWLEDGE_NOW]: debug builds acknowledge immediately (Play refunds purchases left
 *    unacknowledged for three days, and debug testers have no server verdict to wait for).
 *  - [DEFER_UNTIL_VERIFIED]: release builds with the authorization server wait for its
 *    verdict, so a purchase the server authoritatively rejects stays unacknowledged and
 *    Play auto-refunds it.
 *  - [DO_NOT_ACKNOWLEDGE]: unrecognised or already-acknowledged purchase; nothing to do.
 */
internal enum class AcknowledgementPlan { ACKNOWLEDGE_NOW, DEFER_UNTIL_VERIFIED, DO_NOT_ACKNOWLEDGE }

/**
 * Latest Play purchase-flow outcome (additive UI signal): the BillingResponseCode from
 * onPurchasesUpdated, or [BillingRepository.PURCHASE_FLOW_VERIFICATION_REJECTED] when the
 * authorization server authoritatively rejects a verified purchase. Monotonic [sequence]
 * lets observers ignore events that predate when they started waiting.
 */
data class PurchaseFlowResult(
    val code: Int,
    val sequence: Long,
    val productId: String? = null
) {
    val isUserCancelled: Boolean get() = code == BillingClient.BillingResponseCode.USER_CANCELED
    val isOk: Boolean get() = code == BillingClient.BillingResponseCode.OK
    val isVerificationRejected: Boolean
        get() = code == BillingRepository.PURCHASE_FLOW_VERIFICATION_REJECTED
}

/**
 * A server-rejected purchase remembered across process death: SKU, rejection time and the
 * account scope it was rejected for (a rejection under one app account must never block
 * the legitimate owner of the same Play purchase on the same device).
 */
private data class RejectedTokenRecord(
    val tokenHash: String,
    val sku: String,
    val rejectedAtMs: Long,
    val account: String
)

class BillingRepository private constructor(
    private val context: Context?,
    private val prefs: SharedPreferences,
    private val debugMode: Boolean = TestControls.isEnabled,
    private val secureStorage: SecureTokenStorage? = null,
    private val deferAcknowledgement: Boolean = defaultDeferAcknowledgement(),
    initialOnPurchaseVerified: ((productId: String, purchaseToken: String) -> Unit)? = null,
    initialObfuscatedAccountIdProvider: (() -> String?)? = null,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    // Monotonic clock (unaffected by wall-clock steps) for acknowledgement timeout/in-flight checks.
    private val elapsedMs: () -> Long = { System.nanoTime() / 1_000_000L }
) : PurchasesUpdatedListener {

    constructor(context: Context) : this(context, context.getSharedPreferences("safetylog_prefs", Context.MODE_PRIVATE), TestControls.isEnabled, SecureTokenStorage(context))

    // Test-friendly constructor: allows exercising tier/entitlement logic without an Android Context.
    constructor(prefs: SharedPreferences, debugMode: Boolean = TestControls.isEnabled) : this(null, prefs, debugMode, null)

    // Test seam: exercises acknowledgement deferral without an Android Context or Play client.
    internal constructor(prefs: SharedPreferences, debugMode: Boolean, deferAcknowledgement: Boolean) :
        this(null, prefs, debugMode, null, deferAcknowledgement)

    // Optional constructor accepting an explicit SecureTokenStorage (used when callers
    // share a vault instance instead of letting BillingRepository create its own).
    constructor(context: Context, secureStorage: SecureTokenStorage) : this(context, context.getSharedPreferences("safetylog_prefs", Context.MODE_PRIVATE), TestControls.isEnabled, secureStorage)

    // Test seam: exercises rejection retention against a controllable clock and
    // constructor-supplied hooks without an Android Context or Play client.
    internal constructor(
        prefs: SharedPreferences,
        debugMode: Boolean,
        deferAcknowledgement: Boolean,
        nowMs: () -> Long = { System.currentTimeMillis() },
        onPurchaseVerified: ((productId: String, purchaseToken: String) -> Unit)? = null,
        obfuscatedAccountIdProvider: (() -> String?)? = null,
        elapsedMs: () -> Long = { System.nanoTime() / 1_000_000L }
    ) : this(null, prefs, debugMode, null, deferAcknowledgement, onPurchaseVerified, obfuscatedAccountIdProvider, nowMs, elapsedMs)

    /**
     * App-wired constructor: the verification hooks are supplied up front so they exist
     * from construction, before the Play connection can deliver any purchase callback.
     */
    constructor(
        context: Context,
        secureStorage: SecureTokenStorage,
        onPurchaseVerified: ((productId: String, purchaseToken: String) -> Unit)?,
        obfuscatedAccountIdProvider: (() -> String?)?
    ) : this(
        context,
        context.getSharedPreferences("safetylog_prefs", Context.MODE_PRIVATE),
        TestControls.isEnabled,
        secureStorage,
        defaultDeferAcknowledgement(),
        onPurchaseVerified,
        obfuscatedAccountIdProvider
    )

    constructor(prefs: SharedPreferences, secureStorage: SecureTokenStorage?, debugMode: Boolean = TestControls.isEnabled) : this(null, prefs, debugMode, secureStorage)

    constructor(prefs: SharedPreferences, debugMode: Boolean, secureStorage: SecureTokenStorage?) : this(null, prefs, debugMode, secureStorage)

    constructor(secureStorage: SecureTokenStorage, prefs: SharedPreferences, debugMode: Boolean = TestControls.isEnabled) : this(null, prefs, debugMode, secureStorage)

    /**
     * Optional hook invoked after a Play purchase is acknowledged and applied locally.
     * The app uses it to have the authorization server verify the token and reissue a
     * signed snapshot, so a verified purchase is reflected in the authoritative tier.
     */
    var onPurchaseVerified: ((productId: String, purchaseToken: String) -> Unit)? = initialOnPurchaseVerified

    /**
     * Default obfuscated account id for Play checkout, applied by [launchBillingFlow] to every
     * purchase flow so callers cannot forget it. The app wires this to the signed-in user's email.
     */
    var obfuscatedAccountIdProvider: (() -> String?)? = initialObfuscatedAccountIdProvider

    /**
     * Sends the Play acknowledgement for a token and reports whether Play confirmed it.
     * Production leaves this null (the BillingClient is used); tests inject a fake so the
     * failed-acknowledgement path is exercised without Play.
     */
    internal var acknowledgementSender: ((purchaseToken: String, onResult: (Boolean) -> Unit) -> Unit)? = null

    /**
     * Invoked when a failed acknowledgement scheduled a bounded retry: the app launches a
     * coroutine for [delayMs][Long] and then calls [retryPendingAcknowledgement]. Kept as a
     * hook because the repository owns no coroutine scope.
     */
    internal var onAcknowledgementRetryNeeded: ((purchaseToken: String, delayMs: Long) -> Unit)? = null

    private val _currentTier = MutableStateFlow(loadInitialTier())
    val currentTier: StateFlow<SubscriptionTier> = _currentTier.asStateFlow()

    private val _paymentStatus = MutableStateFlow(loadInitialPaymentStatus())
    val paymentStatus: StateFlow<PaymentStatus> = _paymentStatus.asStateFlow()

    private val _enterpriseSeats = MutableStateFlow(prefs.getInt(KEY_ENTERPRISE_SEATS, DEFAULT_ENTERPRISE_SEATS).coerceAtLeast(1))
    val enterpriseSeats: StateFlow<Int> = _enterpriseSeats.asStateFlow()

    private val _hasOneTimeAdFree = MutableStateFlow(
        prefs.getBoolean(KEY_ONE_TIME_AD_FREE, false)
    )
    val hasOneTimeAdFree: StateFlow<Boolean> = _hasOneTimeAdFree.asStateFlow()

    // Keystore-encrypted webhook secret / roster are decrypted synchronously here.
    // Accepted tradeoff: app wiring constructs the repository inside a background
    // appScope.launch, so the normal path never decrypts on main; a lazy main-thread
    // fallback blocks briefly instead. Deferring the decrypt is not an option: until it
    // finished the flows exposed empty values that settings forms could save back, wiping
    // the stored secret/roster.
    private val _companyOAuthConfig = MutableStateFlow(loadInitialCompanyOAuthConfig())
    val companyOAuthConfig: StateFlow<CompanyOAuthConfig> = _companyOAuthConfig.asStateFlow()

    private val _teamMembers = MutableStateFlow<List<TeamMember>>(loadInitialTeamMembers())
    val teamMembers: StateFlow<List<TeamMember>> = _teamMembers.asStateFlow()

    private val _productDetailsMap = MutableStateFlow<Map<String, ProductDetails>>(emptyMap())
    val productDetailsMap: StateFlow<Map<String, ProductDetails>> = _productDetailsMap.asStateFlow()

    // Effective Tier: dynamically locks down to Free (or Ad-Free if lifetime owned) when subscription is cancelled or payment fails
    private val _effectiveTier = MutableStateFlow(calculateEffectiveTier(_currentTier.value, _paymentStatus.value, _hasOneTimeAdFree.value))
    val effectiveTier: StateFlow<SubscriptionTier> = _effectiveTier.asStateFlow()

    // Additive UI signal of the latest Play purchase-flow outcome (cancel/error/verification
    // rejection). Observers compare sequence numbers; the repository owns no coroutine scope.
    private val purchaseFlowSequence = java.util.concurrent.atomic.AtomicLong(0L)
    private val _purchaseFlowResult = MutableStateFlow<PurchaseFlowResult?>(null)
    val purchaseFlowResult: StateFlow<PurchaseFlowResult?> = _purchaseFlowResult.asStateFlow()

    private fun emitPurchaseFlowResult(code: Int, productId: String? = null) {
        _purchaseFlowResult.value = PurchaseFlowResult(code, purchaseFlowSequence.incrementAndGet(), productId)
    }

    // Backward-compatible flow: true only for a paid *subscription* in good standing.
    // AD_FREE is the lifetime ad-removal license and must not unlock Pro-only quotas.
    private val _isProUser = MutableStateFlow(
        _effectiveTier.value == SubscriptionTier.INDIVIDUAL_PRO ||
            _effectiveTier.value == SubscriptionTier.ENTERPRISE
    )
    val isProUser: StateFlow<Boolean> = _isProUser.asStateFlow()

    // Flag: false if Free (banner ads displayed); true if paid (ads removed)
    private val _isAdFree = MutableStateFlow(_effectiveTier.value.isAdFree)
    val isAdFree: StateFlow<Boolean> = _isAdFree.asStateFlow()

    // Flag: true if plan includes cross-account / team sharing ($0.99/mo or $0.50/seat Enterprise) and active
    private val _canShareBetweenAccounts = MutableStateFlow(_effectiveTier.value.allowsSharing)
    val canShareBetweenAccounts: StateFlow<Boolean> = _canShareBetweenAccounts.asStateFlow()

    // Flag: true only if company has an active Enterprise subscription and payment delivered
    private val _canUseCompanyOAuth = MutableStateFlow(_effectiveTier.value.isEnterprise && _paymentStatus.value.isGoodStanding)
    val canUseCompanyOAuth: StateFlow<Boolean> = _canUseCompanyOAuth.asStateFlow()

    // Purchase tokens whose Play acknowledgement is waiting on server verification, and
    // tokens already sent for verification in this process (queryPurchases re-delivers an
    // unacknowledged purchase until it is acknowledged).
    private val pendingAckTokens: MutableSet<String> = ConcurrentHashMap.newKeySet()
    // Tokens with a server verification currently in flight or already resolved positively
    // (queryPurchases re-delivers an unacknowledged purchase until it is acknowledged, and
    // redelivery must not start a parallel verification). An inconclusive (KEEP) verdict
    // releases the token again so a scheduled retry or a Play re-query can re-verify it.
    private val verificationRequestedTokens: MutableSet<String> = ConcurrentHashMap.newKeySet()
    // Tokens the server accepted (VERIFIED): released from the in-flight set and remembered
    // so a Play redelivery of a still-unacknowledged purchase re-acknowledges it without a
    // second verification call.
    private val verifiedTokens: MutableSet<String> = ConcurrentHashMap.newKeySet()
    // Tokens whose verification could not start because no signed snapshot was cached yet
    // (restore not finished, or the payer is signed out). A later stored snapshot re-queries
    // Play for these instead of leaving them stranded until the next process start.
    private val missingSnapshotTokens: MutableSet<String> = ConcurrentHashMap.newKeySet()
    // Product type ("subs"/"inapp") of each missing-snapshot token so an OK Play query for
    // one product type only consumes the work that query could have re-delivered.
    private val missingSnapshotProductType: ConcurrentHashMap<String, String> = ConcurrentHashMap()
    // Tokens whose verification ended inconclusive (KEEP: 401/429/5xx/Network/...): even
    // though the purchase was acknowledged, the next stored signed snapshot must re-query
    // Play so a paying customer is not stuck on a FREE snapshot until process restart.
    private val needsReverifyTokens: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val needsReverifyProductType: ConcurrentHashMap<String, String> = ConcurrentHashMap()
    // In-process retry bookkeeping for inconclusive verifications: attempts consumed per
    // token and when the next scheduled retry becomes due.
    private val verificationAttempts: ConcurrentHashMap<String, Int> = ConcurrentHashMap()
    private val verificationNextRetryAtMs: ConcurrentHashMap<String, Long> = ConcurrentHashMap()
    // Monotonic-clock twin of the verification retry deadline: a backward wall-clock step
    // after a KEEP verdict must not make the scheduled retry look "not due" and drop it.
    private val verificationNextRetryAtElapsedMs: ConcurrentHashMap<String, Long> = ConcurrentHashMap()
    // Bounded re-acknowledgement bookkeeping: Play's acknowledge call can fail or never
    // answer (service disconnected) while the purchase stays unacknowledged and would be
    // auto-refunded after three days. A failed ack puts the token back as pending and
    // records the next retry time; the app schedules the retry through
    // [onAcknowledgementRetryNeeded] and calls [retryPendingAcknowledgement].
    private val ackAttempts: ConcurrentHashMap<String, Int> = ConcurrentHashMap()
    private val ackNextRetryAtMs: ConcurrentHashMap<String, Long> = ConcurrentHashMap()
    // When the current Play acknowledgement call was sent per token. The token stays pending
    // until Play answers OK; a lost callback (disconnect mid-call) is detected once this is
    // older than ACK_CALLBACK_TIMEOUT_MS and the scheduled retry re-sends the acknowledgement.
    private val ackSentAtMs: ConcurrentHashMap<String, Long> = ConcurrentHashMap()
    // Monotonic-clock twins of the ack deadline/in-flight timestamps: a wall-clock step
    // backward can no longer make the retry check skip ("not due") or the in-flight guard
    // think a call was just sent, which previously stranded a purchase unacknowledged.
    private val ackSentAtElapsedMs: ConcurrentHashMap<String, Long> = ConcurrentHashMap()
    private val ackNextRetryAtElapsedMs: ConcurrentHashMap<String, Long> = ConcurrentHashMap()
    // Tokens the authorization server authoritatively rejected: Play keeps re-delivering
    // the unacknowledged purchase, which must not re-apply the rejected grant. Tracked for
    // this process as raw token -> account scopes that rejected it, and across process death
    // as SHA-256 hashes (never the raw token) with SKU + time + account scope in plain prefs.
    private val rejectedTokens: ConcurrentHashMap<String, MutableSet<String>> = ConcurrentHashMap()
    private val rejectedTokenRecords: ConcurrentHashMap<String, RejectedTokenRecord> =
        loadRejectedTokenRecords()
    // Rejection records are written from the verification coroutine (IO) and pruned from
    // Play's main-thread callbacks, so compound prune/persist updates take this lock.
    private val rejectedTokenLock = Any()
    // SKU recorded per tracked token so the sets above can be pruned against the Play
    // query result for the matching product type and never grow without bound. trackedAtMs
    // is when the token first entered tracking: a Play query answer that started before
    // (less the guard window) cannot know about that token, so it must not prune it.
    private val trackedSkuByToken: MutableMap<String, String> = ConcurrentHashMap()
    private val trackedAtByToken: ConcurrentHashMap<String, Long> = ConcurrentHashMap()

    private val billingClient: BillingClient? = context?.let {
        BillingClient.newBuilder(it)
            .setListener(this)
            .enablePendingPurchases(
                PendingPurchasesParams.newBuilder()
                    .enableOneTimeProducts()
                    .build()
            )
            .build()
    }

    init {
        // Legacy builds wrote the raw Play purchase token into plaintext prefs; never keep it.
        if (prefs.contains(KEY_LEGACY_PURCHASE_TOKEN)) prefs.edit().remove(KEY_LEGACY_PURCHASE_TOKEN).apply()
        if (pruneExpiredRejectedTokens(nowMs())) persistRejectedTokenRecords()
        startBillingConnection()
        recalculateEntitlements()
    }

    private fun loadInitialTier(): SubscriptionTier {
        val savedName = prefs.getString(KEY_SUBSCRIPTION_TIER, null)
        if (savedName != null) {
            try {
                return SubscriptionTier.valueOf(savedName)
            } catch (_: Exception) {}
        }
        // Legacy check
        return if (prefs.getBoolean(KEY_IS_PRO, false)) {
            SubscriptionTier.INDIVIDUAL_PRO
        } else {
            SubscriptionTier.FREE
        }
    }

    private fun loadInitialPaymentStatus(): PaymentStatus {
        val savedName = prefs.getString(KEY_PAYMENT_STATUS, null)
        if (savedName != null) {
            try {
                return PaymentStatus.valueOf(savedName)
            } catch (_: Exception) {}
        }
        return PaymentStatus.ACTIVE
    }

    /** True when [value] looks like a Keystore AES-GCM envelope (ivBase64:cipherBase64). */
    private fun isEncryptedEnvelope(value: String): Boolean {
        val payload = com.safetylog.app.data.auth.EncryptedPayload.fromSerialized(value) ?: return false
        val base64Pattern = Regex("^[A-Za-z0-9+/=_-]+$")
        return payload.ivBase64.matches(base64Pattern) && payload.cipherTextBase64.matches(base64Pattern)
    }

    /**
     * Decrypts a stored sensitive pref synchronously (Keystore work on the constructing
     * thread — see the tradeoff note where the config/roster flows are declared). Legacy
     * plaintext values pass through; an envelope this build cannot open fails closed.
     */
    private fun decryptPrefString(stored: String?): String? {
        if (stored.isNullOrBlank()) return null
        val decrypted = secureStorage?.decryptString(stored)
        if (decrypted != null) return decrypted
        return if (isEncryptedEnvelope(stored)) null else stored
    }

    private fun loadInitialCompanyOAuthConfig(): CompanyOAuthConfig {
        val companyName = prefs.getString(KEY_COMPANY_NAME, "") ?: ""
        val domain = prefs.getString(KEY_COMPANY_DOMAIN, "") ?: ""
        val providerStr = prefs.getString(KEY_COMPANY_PROVIDER, null)
        val provider = if (providerStr != null) {
            try { CompanyOAuthProvider.valueOf(providerStr) } catch (_: Exception) { CompanyOAuthProvider.CORPORATE_SAML }
        } else CompanyOAuthProvider.CORPORATE_SAML
        val tenant = prefs.getString(KEY_COMPANY_TENANT, "") ?: ""
        val clientId = prefs.getString(KEY_COMPANY_CLIENT_ID, "") ?: ""
        val ssoUrl = prefs.getString(KEY_COMPANY_SSO_URL, "") ?: ""
        val enforce = prefs.getBoolean(KEY_COMPANY_ENFORCE_DOMAIN, true)
        val isConfigured = prefs.getBoolean(KEY_COMPANY_IS_CONFIGURED, false)
        val webhookUrl = prefs.getString(KEY_COMPANY_WEBHOOK_URL, "") ?: ""
        val webhookSecret = decryptPrefString(prefs.getString(KEY_COMPANY_WEBHOOK_SECRET, "")) ?: ""
        val webhookAuto = prefs.getBoolean(KEY_COMPANY_WEBHOOK_AUTO, false)
        val driveUri = prefs.getString(KEY_COMPANY_DRIVE_URI, "") ?: ""
        val driveName = prefs.getString(KEY_COMPANY_DRIVE_NAME, "") ?: ""
        val driveAuto = prefs.getBoolean(KEY_COMPANY_DRIVE_AUTO, false)

        return CompanyOAuthConfig(
            companyName = companyName,
            corporateDomain = domain,
            provider = provider,
            tenantIdOrDomain = tenant,
            clientId = clientId,
            ssoEntryPointUrl = ssoUrl,
            enforceDomainRestriction = enforce,
            isConfigured = isConfigured,
            webhookUrl = webhookUrl,
            webhookSecret = webhookSecret,
            webhookAutoDispatch = webhookAuto,
            cloudDriveFolderUri = driveUri,
            cloudDriveFolderName = driveName,
            cloudDriveAutoBackup = driveAuto
        )
    }

    private fun loadInitialTeamMembers(): List<TeamMember> {
        parseTeamMembers(decryptPrefString(prefs.getString(KEY_TEAM_MEMBERS, null)))?.let { return it }
        if (!debugMode) return emptyList()
        return listOf(
            TeamMember(
                email = "admin@safetylog.internal",
                name = "Lead Safety Officer",
                role = UserRole.ACCOUNT_ADMIN,
                addedEpochMs = System.currentTimeMillis() - 86400000L * 7,
                isActive = true
            ),
            TeamMember(
                email = "inspector.davis@safetylog.internal",
                name = "Marcus Davis",
                role = UserRole.USER,
                addedEpochMs = System.currentTimeMillis() - 86400000L * 3,
                isActive = true
            )
        )
    }

    /**
     * Parses a roster JSON payload; returns null when [rawJson] is absent/unparsable. A
     * present-but-empty roster array parses to an empty list (clears the roster), while a
     * blank payload is treated as absent (keeps the debug roster fallback).
     */
    private fun parseTeamMembers(rawJson: String?): List<TeamMember>? {
        if (rawJson.isNullOrBlank()) return null
        return try {
            val array = JSONArray(rawJson)
            val list = mutableListOf<TeamMember>()
            for (i in 0 until array.length()) {
                val obj = array.getJSONObject(i)
                val id = obj.optString("id", UUID.randomUUID().toString())
                val email = obj.optString("email", "")
                val name = obj.optString("name", "")
                val roleStr = obj.optString("role", UserRole.USER.name)
                val role = UserRole.fromLegacy(roleStr)
                val addedEpochMs = obj.optLong("addedEpochMs", System.currentTimeMillis())
                val isActive = obj.optBoolean("isActive", true)
                if (email.isNotBlank()) {
                    list.add(TeamMember(id = id, email = email, name = name, role = role, addedEpochMs = addedEpochMs, isActive = isActive))
                }
            }
            list
        } catch (_: Exception) {
            null
        }
    }

    private fun recalculateEntitlements() {
        val effective = calculateEffectiveTier(_currentTier.value, _paymentStatus.value, _hasOneTimeAdFree.value)
        _effectiveTier.value = effective
        _isProUser.value = effective == SubscriptionTier.INDIVIDUAL_PRO ||
            effective == SubscriptionTier.ENTERPRISE
        _isAdFree.value = effective.isAdFree
        _canShareBetweenAccounts.value = effective.allowsSharing
        _canUseCompanyOAuth.value = (effective.isEnterprise && _paymentStatus.value.isGoodStanding)
    }

    private var reconnectAttempts = 0

    private fun startBillingConnection() {
        val client = billingClient ?: return
        client.startConnection(object : BillingClientStateListener {
            override fun onBillingSetupFinished(billingResult: BillingResult) {
                if (billingResult.responseCode == BillingClient.BillingResponseCode.OK) {
                    reconnectAttempts = 0
                    queryPurchases()
                    queryProductDetails()
                }
            }

            override fun onBillingServiceDisconnected() {
                // Bounded reconnect/retry so Play Billing reconnects cleanly instead of
                // staying disconnected. Back off exponentially, capped at 16s, max 5 tries.
                if (reconnectAttempts >= MAX_RECONNECT_ATTEMPTS) return
                val attempt = reconnectAttempts
                reconnectAttempts++
                val delayMs = (1000L shl attempt).coerceAtMost(16000L)
                android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                    if (billingClient.isReady) {
                        reconnectAttempts = 0
                        return@postDelayed
                    }
                    startBillingConnection()
                }, delayMs)
            }
        })
    }

    fun queryProductDetails() {
        val productList = listOf(
            QueryProductDetailsParams.Product.newBuilder()
                .setProductId(SKU_AD_FREE)
                .setProductType(BillingClient.ProductType.INAPP)
                .build(),
            QueryProductDetailsParams.Product.newBuilder()
                .setProductId(SKU_INDIVIDUAL_PRO)
                .setProductType(BillingClient.ProductType.SUBS)
                .build(),
            QueryProductDetailsParams.Product.newBuilder()
                .setProductId(SKU_ENTERPRISE_SEAT)
                .setProductType(BillingClient.ProductType.SUBS)
                .build()
        )

        val params = QueryProductDetailsParams.newBuilder()
            .setProductList(productList)
            .build()

        billingClient?.queryProductDetailsAsync(params) { billingResult, result ->
            if (billingResult.responseCode == BillingClient.BillingResponseCode.OK) {
                _productDetailsMap.value = result.productDetailsList.associateBy { it.productId }
            }
        }
    }

    /**
     * Launches the official Google Play In-App Billing checkout flow.
     * If BillingClient is not connected, product details are pending Play Store approval,
     * or running in a test environment without Play Store, falls back seamlessly to
     * local self-service simulation to ensure no workflow breaks.
     *
     * @return true if Google Play Billing flow was successfully launched; false if fell back to simulation.
     */
    fun launchBillingFlow(
        activity: Activity,
        tier: SubscriptionTier,
        enterpriseSeats: Int = 5,
        obfuscatedAccountId: String? = null
    ): Boolean {
        val sku = when (tier) {
            SubscriptionTier.AD_FREE -> SKU_AD_FREE
            SubscriptionTier.INDIVIDUAL_PRO -> SKU_INDIVIDUAL_PRO
            SubscriptionTier.ENTERPRISE -> SKU_ENTERPRISE_SEAT
            SubscriptionTier.FREE -> {
                setTier(SubscriptionTier.FREE)
                return false
            }
        }

        val details = _productDetailsMap.value[sku]
        if (details == null || billingClient?.isReady != true) {
            // Simulation/offline fallback is DEBUG-only; in release builds we never
            // grant paid tiers for free. Return false so the UI can surface an
            // unavailable/error message instead of unlocking Pro/Enterprise.
            if (debugMode) {
                setTier(tier)
                if (tier == SubscriptionTier.ENTERPRISE) {
                    setEnterpriseSeats(enterpriseSeats)
                }
            }
            return false
        }

        // Quantity: Billing 7/8/9 removed ProductDetailsParams.Builder.setQuantity(); a
        // multi-seat subscription quantity is configured on the Play Console offer, not
        // requested here. Enterprise seat count comes from the signed server snapshot.
        val productDetailsParamsList = when (details.productType) {
            BillingClient.ProductType.SUBS -> {
                val offerToken = details.subscriptionOfferDetails?.firstOrNull()?.offerToken
                if (offerToken.isNullOrBlank()) {
                    // A subscription without an offer token cannot be purchased; never
                    // hand an invalid BillingFlow to Play.
                    Log.w(TAG, "Subscription product ${details.productId} has no usable offer token")
                    return false
                }
                listOf(
                    BillingFlowParams.ProductDetailsParams.newBuilder()
                        .setProductDetails(details)
                        .setOfferToken(offerToken)
                        .build()
                )
            }
            else -> {
                listOf(
                    BillingFlowParams.ProductDetailsParams.newBuilder()
                        .setProductDetails(details)
                        .build()
                )
            }
        }

        val flowBuilder = BillingFlowParams.newBuilder()
            .setProductDetailsParamsList(productDetailsParamsList)
        // Centralized so every checkout path carries the account id, not just callers that pass it.
        val accountId = obfuscatedAccountId?.takeIf { it.isNotBlank() }
            ?: obfuscatedAccountIdProvider?.invoke()?.takeIf { it.isNotBlank() }
        if (accountId != null) {
            flowBuilder.setObfuscatedAccountId(accountId)
        }
        val billingFlowParams = flowBuilder.build()

        val client = billingClient
        val result = client.launchBillingFlow(activity, billingFlowParams)
        return result.responseCode == BillingClient.BillingResponseCode.OK
    }

    fun queryPurchases() {
        val client = billingClient ?: return
        // 1. Query active subscriptions (Individual Pro $0.99/mo & Enterprise $0.50/seat/mo)
        val subsParams = QueryPurchasesParams.newBuilder()
            .setProductType(BillingClient.ProductType.SUBS)
            .build()
        // Captured before issuing the query so a rejection recorded while the answer is in
        // flight is never pruned by a result that predates it.
        val subsQueryStartedAt = nowMs()

        client.queryPurchasesAsync(subsParams) { billingResult, purchases ->
            val responseOk = billingResult.responseCode == BillingClient.BillingResponseCode.OK
            onQueryPurchasesResponse(PRODUCT_TYPE_SUBS, responseOk)
            if (responseOk) {
                pruneTrackingAfterQuery(PRODUCT_TYPE_SUBS, purchases.map { it.purchaseToken }.toSet(), subsQueryStartedAt)
                var foundActiveSubscription = false
                var foundPendingPurchase = false
                for (purchase in purchases) {
                    when (purchase.purchaseState) {
                        Purchase.PurchaseState.PURCHASED -> {
                            foundActiveSubscription = true
                            handleValidPurchase(purchase)
                        }
                        Purchase.PurchaseState.PENDING -> {
                            // Ignore/mark pending cleanly; do not revoke entitlements.
                            foundPendingPurchase = true
                        }
                        else -> { /* ignore */ }
                    }
                }
                // Reconcile with Play: if a recurring tier is persisted locally but Play reports
                // no active subscription (cancelled at period end, refunded, revoked), the paid
                // entitlement must be revoked immediately instead of lingering forever.
                if (!foundActiveSubscription && !foundPendingPurchase &&
                    (_currentTier.value == SubscriptionTier.INDIVIDUAL_PRO ||
                        _currentTier.value == SubscriptionTier.ENTERPRISE)
                ) {
                    Log.w(TAG, "No active Play subscription found; revoking recurring entitlement")
                    markPaymentFailed()
                }
            }
        }

        // 2. Query active one-time in-app purchases (Ad-Free $2.99 flat)
        val inAppParams = QueryPurchasesParams.newBuilder()
            .setProductType(BillingClient.ProductType.INAPP)
            .build()
        val inAppQueryStartedAt = nowMs()

        client.queryPurchasesAsync(inAppParams) { billingResult, purchases ->
            val responseOk = billingResult.responseCode == BillingClient.BillingResponseCode.OK
            onQueryPurchasesResponse(PRODUCT_TYPE_INAPP, responseOk)
            if (responseOk) {
                pruneTrackingAfterQuery(PRODUCT_TYPE_INAPP, purchases.map { it.purchaseToken }.toSet(), inAppQueryStartedAt)
                val hasAdFreePurchase = purchases.any {
                    it.purchaseState == Purchase.PurchaseState.PURCHASED && it.products.contains(SKU_AD_FREE)
                }
                for (purchase in purchases) {
                    when (purchase.purchaseState) {
                        Purchase.PurchaseState.PURCHASED -> handleValidPurchase(purchase)
                        Purchase.PurchaseState.PENDING -> { /* ignore pending cleanly */ }
                        else -> { /* ignore */ }
                    }
                }
                // A refunded/revoked lifetime license must no longer grant ad-free access.
                if (!hasAdFreePurchase && _hasOneTimeAdFree.value) {
                    Log.w(TAG, "Ad-free license no longer reported by Play; revoking")
                    _hasOneTimeAdFree.value = false
                    prefs.edit().remove(KEY_ONE_TIME_AD_FREE).apply()
                    if (_currentTier.value == SubscriptionTier.AD_FREE) {
                        applyTier(SubscriptionTier.FREE, preserveOneTimeAdFree = false)
                    } else {
                        recalculateEntitlements()
                    }
                }
            }
        }
    }

    override fun onPurchasesUpdated(billingResult: BillingResult, purchases: MutableList<Purchase>?) {
        if (billingResult.responseCode == BillingClient.BillingResponseCode.OK && purchases != null) {
            for (purchase in purchases) {
                if (purchase.purchaseState == Purchase.PurchaseState.PURCHASED) {
                    // Acknowledgement is centralised in handleValidPurchase (immediately in
                    // debug, after server verification in release) so purchases discovered
                    // via queryPurchases follow the same path.
                    handleValidPurchase(purchase)
                }
            }
        }
        // Always publish the flow outcome so UIs waiting on a purchase can clear on cancel/error.
        emitPurchaseFlowResult(billingResult.responseCode, purchases?.firstOrNull()?.products?.firstOrNull())
    }

    private fun handleValidPurchase(purchase: Purchase) {
        handleRecognizedPurchase(
            products = purchase.products,
            purchaseToken = purchase.purchaseToken,
            isAcknowledged = purchase.isAcknowledged
        )
    }

    /**
     * Applies a Play purchase to local state (called from onPurchasesUpdated and
     * queryPurchases with PURCHASED state). In release-like builds the Play
     * acknowledgement is deferred until the authorization server has verified the purchase
     * ([acknowledgePendingPurchase]); debug builds acknowledge immediately.
     */
    internal fun handleRecognizedPurchase(
        products: List<String>,
        purchaseToken: String,
        isAcknowledged: Boolean
    ) {
        // Only explicitly recognised SKUs grant a paid entitlement, and only recognised
        // purchases are acknowledged. An unknown SKU must never upgrade the user to Pro,
        // and must stay unacknowledged so Play auto-refunds it.
        val purchasedSku = recognizedSku(products)
        if (purchasedSku == null) {
            Log.w(TAG, "Ignoring purchase with unrecognised product IDs: $products")
            return
        }

        // Play keeps re-delivering a purchase left unacknowledged after an authoritative
        // server rejection: never re-apply that rejected grant (also across process death —
        // the persisted hash check makes a redelivered rejected token ineligible again).
        if (isRejectedToken(purchaseToken)) {
            Log.w(TAG, "Ignoring previously rejected purchase token for $purchasedSku")
            return
        }

        when (acknowledgementPlan(purchasedSku, isAcknowledged, deferAcknowledgement)) {
            AcknowledgementPlan.ACKNOWLEDGE_NOW -> acknowledgePurchaseToken(purchaseToken)
            AcknowledgementPlan.DEFER_UNTIL_VERIFIED -> {
                pendingAckTokens.add(purchaseToken)
                trackTokenSku(purchaseToken, purchasedSku)
            }
            AcknowledgementPlan.DO_NOT_ACKNOWLEDGE -> Unit
        }

        // Do not downgrade an active Pro/Enterprise subscription to AD_FREE.
        val hasHigherActiveTier = (_currentTier.value == SubscriptionTier.INDIVIDUAL_PRO ||
            _currentTier.value == SubscriptionTier.ENTERPRISE) && _paymentStatus.value.isGoodStanding
        val isAdFreePurchase = purchasedSku == SKU_AD_FREE
        if (isAdFreePurchase) {
            _hasOneTimeAdFree.value = true
            prefs.edit().putBoolean(KEY_ONE_TIME_AD_FREE, true).apply()
        }

        when (purchasedSku) {
            SKU_ENTERPRISE_SEAT -> {
                // Seat count is NOT read from purchase.quantity: Play Billing 7+ has no
                // per-flow quantity and reports 1 here, which would cap a multi-seat buyer
                // before the server snapshot arrives. The signed snapshot sync
                // (syncSeatsFromAuthority) is the only seat authority.
                applyTier(SubscriptionTier.ENTERPRISE, true)
            }
            SKU_INDIVIDUAL_PRO -> applyTier(SubscriptionTier.INDIVIDUAL_PRO, true)
            SKU_AD_FREE -> if (!hasHigherActiveTier) applyTier(SubscriptionTier.AD_FREE, true)
            // isAdFreePurchase && hasHigherActiveTier: keep active higher tier; do not downgrade.
        }

        // Every recognised purchase is routed through server verification, including an
        // AD_FREE purchase made while a higher tier is active: the server has to record
        // the lifetime licence so the deferred purchase is acknowledged (Play auto-refunds
        // purchases left unacknowledged), while the local subscription tier stays as-is.
        // queryPurchases re-delivers an unacknowledged purchase on every query, so start
        // verification only when no verification is already in flight for the token, and
        // only when a hook actually takes it — otherwise it stays retryable on the next
        // Play query. An inconclusive verdict releases the claim again
        // ([scheduleVerificationRetry] / [releaseVerificationRequest]) so a later Play
        // delivery re-verifies it. A token the server already accepted (VERIFIED) is not
        // verified again: a redelivery (still unacknowledged because the Play ack failed or
        // raced) only retries the acknowledgement.
        val verificationHook = onPurchaseVerified
        if (verificationHook != null) {
            if (purchaseToken in verifiedTokens) {
                if (purchaseToken in pendingAckTokens) acknowledgePendingPurchase(purchaseToken)
            } else if (verificationRequestedTokens.add(purchaseToken)) {
                trackTokenSku(purchaseToken, purchasedSku)
                try {
                    verificationHook.invoke(purchasedSku, purchaseToken)
                } catch (e: Exception) {
                    // Leave the token retryable instead of stranding it as "verification sent".
                    verificationRequestedTokens.remove(purchaseToken)
                    Log.e(TAG, "Purchase verification hook failed for $purchasedSku", e)
                }
            }
        }
    }

    /**
     * Sends a debug-mode immediate acknowledgement (no deferred bookkeeping to update;
     * a failure is logged by [sendPlayAcknowledgement]).
     */
    private fun acknowledgePurchaseToken(purchaseToken: String) {
        try {
            sendPlayAcknowledgement(purchaseToken) { /* outcome already logged */ }
        } catch (e: Exception) {
            Log.e(TAG, "Play acknowledgement call failed", e)
        }
    }

    /**
     * Sends the Play acknowledgement for [purchaseToken] and reports the outcome to
     * [onResult]. Unit-test repositories have no BillingClient, so there "sent" resolves to
     * true and the in-memory bookkeeping behaves as before.
     */
    private fun sendPlayAcknowledgement(purchaseToken: String, onResult: (Boolean) -> Unit) {
        val sender = acknowledgementSender
        if (sender != null) {
            sender(purchaseToken, onResult)
            return
        }
        val client = billingClient
        if (client == null) {
            onResult(true)
            return
        }
        val params = AcknowledgePurchaseParams.newBuilder()
            .setPurchaseToken(purchaseToken)
            .build()
        client.acknowledgePurchase(params) { result ->
            if (result.responseCode != BillingClient.BillingResponseCode.OK) {
                Log.w(TAG, "Failed to acknowledge purchase: ${result.debugMessage}")
            }
            onResult(result.responseCode == BillingClient.BillingResponseCode.OK)
        }
    }

    /**
     * Acknowledges a purchase whose server verification was accepted (VERIFIED) or
     * inconclusive (KEEP), or re-sends a failed/timed-out acknowledgement. Only tokens
     * this process deferred are acknowledged here: a purchase the server authoritatively
     * rejected stays unacknowledged so Play refunds it.
     *
     * The token stays pending until Play confirms the acknowledgement. On a non-OK answer
     * (or a throwing Play call) a bounded re-acknowledgement is scheduled. A callback that
     * never arrives (Play disconnected mid-call) is covered by the callback-timeout retry
     * scheduled here: once [ACK_CALLBACK_TIMEOUT_MS] passes, [retryPendingAcknowledgement]
     * re-sends it, so a paid purchase cannot be left unacknowledged (Play auto-refunds
     * after three days).
     */
    fun acknowledgePendingPurchase(purchaseToken: String) {
        if (purchaseToken.isBlank()) return
        if (isRejectedToken(purchaseToken)) return
        if (purchaseToken !in pendingAckTokens) {
            Log.w(TAG, "No deferred acknowledgement pending for this purchase token")
            return
        }
        val now = nowMs()
        val elapsed = elapsedMs()
        val inFlightElapsed = ackSentAtElapsedMs[purchaseToken]
        if (inFlightElapsed != null && elapsed - inFlightElapsed < ACK_CALLBACK_TIMEOUT_MS) {
            // A send is already in flight; rely on its callback or the scheduled retry. Ensure
            // the timeout retry is armed (re-arm if missing) so a skipped call never strands it.
            if (!ackNextRetryAtMs.containsKey(purchaseToken) && !ackNextRetryAtElapsedMs.containsKey(purchaseToken)) {
                ackNextRetryAtMs[purchaseToken] = now + ACK_CALLBACK_TIMEOUT_MS
                ackNextRetryAtElapsedMs[purchaseToken] = elapsed + ACK_CALLBACK_TIMEOUT_MS
                onAcknowledgementRetryNeeded?.invoke(purchaseToken, ACK_CALLBACK_TIMEOUT_MS)
            }
            return
        }
        ackSentAtMs[purchaseToken] = now
        ackSentAtElapsedMs[purchaseToken] = elapsed
        ackNextRetryAtMs[purchaseToken] = now + ACK_CALLBACK_TIMEOUT_MS
        ackNextRetryAtElapsedMs[purchaseToken] = elapsed + ACK_CALLBACK_TIMEOUT_MS
        onAcknowledgementRetryNeeded?.invoke(purchaseToken, ACK_CALLBACK_TIMEOUT_MS)
        val onResult: (Boolean) -> Unit = { ok ->
            ackSentAtMs.remove(purchaseToken, now)
            ackSentAtElapsedMs.remove(purchaseToken, elapsed)
            if (ok) {
                pendingAckTokens.remove(purchaseToken)
                ackAttempts.remove(purchaseToken)
                ackNextRetryAtMs.remove(purchaseToken)
                ackNextRetryAtElapsedMs.remove(purchaseToken)
            } else {
                handleAcknowledgementFailure(purchaseToken)
            }
        }
        try {
            sendPlayAcknowledgement(purchaseToken, onResult)
        } catch (e: Exception) {
            Log.e(TAG, "Play acknowledgement call failed", e)
            handleAcknowledgementFailure(purchaseToken)
        }
    }

    /** Puts a token whose acknowledgement failed back as pending and schedules a bounded retry. */
    private fun handleAcknowledgementFailure(purchaseToken: String) {
        ackSentAtMs.remove(purchaseToken)
        ackSentAtElapsedMs.remove(purchaseToken)
        if (isRejectedToken(purchaseToken)) return
        pendingAckTokens.add(purchaseToken)
        val attempt = ackAttempts.merge(purchaseToken, 1, Int::plus) ?: 1
        val delayMs = verificationRetryDelayMs(attempt)
        if (delayMs == null) {
            ackNextRetryAtMs.remove(purchaseToken)
            ackNextRetryAtElapsedMs.remove(purchaseToken)
            Log.w(TAG, "Purchase acknowledgement failed and its retry budget is spent")
            return
        }
        ackNextRetryAtMs[purchaseToken] = nowMs() + delayMs
        ackNextRetryAtElapsedMs[purchaseToken] = elapsedMs() + delayMs
        Log.w(TAG, "Purchase acknowledgement failed; retry scheduled in ${delayMs}ms")
        onAcknowledgementRetryNeeded?.invoke(purchaseToken, delayMs)
    }

    /**
     * Re-sends a pending acknowledgement whose failure backoff or callback timeout has
     * elapsed (wall clock OR monotonic clock, so a wall-clock step backward cannot strand the
     * purchase). Returns true when an acknowledgement was attempted, false when the token is
     * not pending, was rejected, or its retry is not due yet.
     */
    fun retryPendingAcknowledgement(purchaseToken: String): Boolean {
        if (purchaseToken.isBlank() || isRejectedToken(purchaseToken)) return false
        if (purchaseToken !in pendingAckTokens) return false
        val wallDue = ackNextRetryAtMs[purchaseToken]
        val elapsedDue = ackNextRetryAtElapsedMs[purchaseToken]
        if (wallDue == null && elapsedDue == null) return false
        val dueByWall = wallDue != null && nowMs() >= wallDue
        val dueByElapsed = elapsedDue != null && elapsedMs() >= elapsedDue
        if (!dueByWall && !dueByElapsed) return false
        acknowledgePendingPurchase(purchaseToken)
        return true
    }

    /**
     * Records that the server accepted [purchaseToken] (VERIFIED): the token is released
     * from the in-flight verification set and remembered as verified so Play redelivery of
     * a still-unacknowledged purchase re-acknowledges it without a second verification.
     */
    fun markPurchaseVerified(purchaseToken: String) {
        if (purchaseToken.isBlank()) return
        verifiedTokens.add(purchaseToken)
        verificationRequestedTokens.remove(purchaseToken)
        clearSnapshotDependentWorkFor(purchaseToken)
        clearVerificationRetryState(purchaseToken)
    }

    /** Test seam: purchase tokens waiting on server verification before acknowledgement. */
    internal fun pendingAcknowledgementTokens(): Set<String> = pendingAckTokens.toSet()

    /** Test seam: tokens the server accepted in this process. */
    internal fun verifiedPurchaseTokens(): Set<String> = verifiedTokens.toSet()

    /** Test seam: tokens whose verification is waiting on a signed snapshot. */
    internal fun missingSnapshotPurchaseTokens(): Set<String> = missingSnapshotTokens.toSet()

    /** Test seam: tokens the authorization server rejected for the signed-in account in this process. */
    internal fun rejectedPurchaseTokens(): Set<String> {
        val account = currentAccountScope()
        return rejectedTokens.filterValues { account in it }.keys.toSet()
    }

    /** Test seam: tokens already sent for verification in this process. */
    internal fun verificationRequestedTokensSnapshot(): Set<String> = verificationRequestedTokens.toSet()

    /** Test seam: tokens awaited for re-verification after an inconclusive (KEEP) verdict. */
    internal fun needsReverifyPurchaseTokens(): Set<String> = needsReverifyTokens.toSet()

    /** Account scope a rejection record is keyed under: the Play obfuscated account id, or "anon". */
    private fun currentAccountScope(): String =
        obfuscatedAccountIdProvider?.invoke()?.trim()?.takeIf { it.isNotBlank() } ?: ANONYMOUS_ACCOUNT

    /** Captures the account scope a purchase verification starts under. */
    internal fun currentVerificationScope(): String = currentAccountScope()

    /**
     * True when [scope] (captured when verification started) is still the current account
     * scope. Verdict handling (reject/verify/ack) must be discarded when the account switched
     * or signed out while the verification request was in flight.
     */
    internal fun isVerificationScopeCurrent(scope: String): Boolean =
        currentAccountScope() == scope

    private fun rejectionKey(purchaseToken: String, account: String = currentAccountScope()): String =
        "$account|${hashPurchaseToken(purchaseToken)}"

    /**
     * Tokens rejected by the server for the CURRENT account in this process, or a previous
     * one (persisted hash records are account-scoped, so another account's rejection can
     * never block the purchase's legitimate owner on the same device).
     */
    internal fun isRejectedToken(purchaseToken: String): Boolean {
        val account = currentAccountScope()
        if (rejectedTokens[purchaseToken]?.contains(account) == true) return true
        return rejectedTokenRecords.containsKey(rejectionKey(purchaseToken, account))
    }

    /** Records an in-process rejection of [purchaseToken] under the current account scope. */
    private fun rememberRejectedInMemory(purchaseToken: String) {
        rejectedTokens
            .computeIfAbsent(purchaseToken) { ConcurrentHashMap.newKeySet() }
            .add(currentAccountScope())
    }

    /**
     * Records an authoritative server rejection of [purchaseToken] and rolls back only the
     * local grant that token produced:
     *  - a rejected AD_FREE token clears the lifetime ad-free licence but leaves an active
     *    Pro/Enterprise subscription alone (a separate Play entitlement this verdict says
     *    nothing about);
     *  - a rejected subscription token reverts the local subscription grant.
     * The token is remembered (in memory and, as a SHA-256 hash with SKU + time, in prefs)
     * so Play's redelivery of the still-unacknowledged purchase cannot re-apply the rejected
     * grant — not even after the app process restarts.
     */
    fun recordVerificationRejection(purchaseToken: String, productId: String) {
        if (purchaseToken.isBlank()) return
        rememberRejectedInMemory(purchaseToken)
        pendingAckTokens.remove(purchaseToken)
        verificationRequestedTokens.remove(purchaseToken)
        verifiedTokens.remove(purchaseToken)
        clearSnapshotDependentWorkFor(purchaseToken)
        clearVerificationRetryState(purchaseToken)
        if (productId.isNotBlank()) trackTokenSku(purchaseToken, productId)
        val sku = productId.ifBlank { trackedSkuByToken[purchaseToken].orEmpty() }
        rememberRejectedToken(purchaseToken, sku, nowMs())
        when (productId) {
            SKU_AD_FREE -> {
                _hasOneTimeAdFree.value = false
                prefs.edit().remove(KEY_ONE_TIME_AD_FREE).apply()
                if (_currentTier.value == SubscriptionTier.AD_FREE) {
                    applyTier(SubscriptionTier.FREE, preserveOneTimeAdFree = false)
                } else {
                    recalculateEntitlements()
                }
            }
            SKU_INDIVIDUAL_PRO -> if (_currentTier.value == SubscriptionTier.INDIVIDUAL_PRO) revertUnverifiedPurchase()
            SKU_ENTERPRISE_SEAT -> if (_currentTier.value == SubscriptionTier.ENTERPRISE) revertUnverifiedPurchase()
            else -> revertUnverifiedPurchase()
        }
        emitPurchaseFlowResult(PURCHASE_FLOW_VERIFICATION_REJECTED, productId.ifBlank { null })
    }

    private fun trackTokenSku(purchaseToken: String, sku: String) {
        trackedSkuByToken[purchaseToken] = sku
        // Keep the original arrival time: a re-delivery must not make an old token look fresh.
        trackedAtByToken.putIfAbsent(purchaseToken, nowMs())
    }

    /**
     * Records an inconclusive server verification (KEEP: 503/401/429/network/etc. — no
     * verdict on the purchase) and returns the delay before the next in-process retry, or
     * null once the bounded retry budget is spent. The token is released from the in-flight
     * set so the scheduled retry or a Play re-query ([reactivateSubscription]) can verify
     * it again. Verified/rejected outcomes clear the retry state.
     *
     * Trade-off: the caller acknowledges the purchase on KEEP, so a retry that later gets
     * an authoritative 402/403 reverts the local grant and records the rejection but cannot
     * un-acknowledge Play — the purchase would need a Play Console refund. Keeping the
     * purchase unacknowledged instead would auto-refund every payer during an outage.
     */
    fun scheduleVerificationRetry(purchaseToken: String): Long? {
        if (purchaseToken.isBlank()) return null
        if (isRejectedToken(purchaseToken)) return null
        verificationRequestedTokens.remove(purchaseToken)
        markPurchaseNeedsReverify(purchaseToken)
        val attempt = verificationAttempts.merge(purchaseToken, 1, Int::plus) ?: 1
        val delayMs = verificationRetryDelayMs(attempt)
        if (delayMs == null) {
            verificationNextRetryAtMs.remove(purchaseToken)
            verificationNextRetryAtElapsedMs.remove(purchaseToken)
            return null
        }
        verificationNextRetryAtMs[purchaseToken] = nowMs() + delayMs
        verificationNextRetryAtElapsedMs[purchaseToken] = elapsedMs() + delayMs
        return delayMs
    }

    /**
     * Releases a token whose verification could not reach a server verdict because no
     * snapshot was available (not restored yet or signed out), without consuming the retry
     * budget, so the next Play delivery retries it.
     */
    fun releaseVerificationRequest(purchaseToken: String) {
        verificationRequestedTokens.remove(purchaseToken)
    }

    /**
     * Releases the verification claim for a token that could not be verified because no
     * signed snapshot was cached yet, and remembers it as waiting on a snapshot: Play keeps
     * the purchase unacknowledged, and the next stored snapshot re-queries Play for it
     * ([hasSnapshotDependentWork] / [onQueryPurchasesResponse]). The token stays pending
     * (never acknowledged) until a server verdict arrives.
     */
    fun markVerificationMissingSnapshot(purchaseToken: String) {
        if (purchaseToken.isBlank()) return
        verificationRequestedTokens.remove(purchaseToken)
        if (!isRejectedToken(purchaseToken)) {
            missingSnapshotTokens.add(purchaseToken)
            trackedSkuByToken[purchaseToken]?.let {
                missingSnapshotProductType[purchaseToken] = productTypeForSku(it)
            }
        }
    }

    /**
     * Records that a purchase's verification ended inconclusive (KEEP) even though it was
     * acknowledged: the next stored signed snapshot re-queries Play so the purchase is
     * re-verified with the fresh snapshot rather than staying locked to an old decision.
     */
    fun markPurchaseNeedsReverify(purchaseToken: String) {
        if (purchaseToken.isBlank()) return
        if (isRejectedToken(purchaseToken)) return
        if (purchaseToken in verifiedTokens) return
        needsReverifyTokens.add(purchaseToken)
        val sku = trackedSkuByToken[purchaseToken]
        if (!sku.isNullOrBlank()) {
            needsReverifyProductType[purchaseToken] = productTypeForSku(sku)
        }
    }

    /** Drops snapshot-dependent bookkeeping for a token that reached a terminal verdict. */
    private fun clearSnapshotDependentWorkFor(purchaseToken: String) {
        missingSnapshotTokens.remove(purchaseToken)
        missingSnapshotProductType.remove(purchaseToken)
        needsReverifyTokens.remove(purchaseToken)
        needsReverifyProductType.remove(purchaseToken)
    }

    /**
     * True when any Play purchase verification is waiting on a signed snapshot: a token
     * that could not be verified at all (missing snapshot) or one whose verified verdict
     * was inconclusive (KEEP) and must be re-queried once a snapshot is (re)stored. Peeks
     * only: the work is consumed by [onQueryPurchasesResponse] when a Play query actually
     * answers OK, so a disconnected/outage query leaves it armed for the next snapshot.
     */
    internal fun hasSnapshotDependentWork(): Boolean =
        missingSnapshotTokens.isNotEmpty() || needsReverifyTokens.isNotEmpty()

    /**
     * Consumes snapshot-dependent work after a Play purchases query for [productType]
     * answered OK: the query answered, so every waiting token of that product type was
     * either re-delivered to verification or is no longer reported by Play. Tokens of the
     * other product type (or with unknown type when a product type is given) stay pending
     * for their own query. Returns true when any work was consumed.
     */
    internal fun consumeSnapshotDependentWork(productType: String? = null): Boolean {
        val waitingMissing = missingSnapshotTokens.filter { token ->
            productType == null ||
                missingSnapshotProductType[token]?.let { it == productType } ?: true
        }
        val waitingReverify = needsReverifyTokens.filter { token ->
            productType == null ||
                needsReverifyProductType[token]?.let { it == productType } ?: true
        }
        if (waitingMissing.isEmpty() && waitingReverify.isEmpty()) return false
        waitingMissing.forEach { token ->
            clearSnapshotDependentWorkFor(token)
            clearVerificationRetryState(token)
        }
        waitingReverify.forEach { token ->
            needsReverifyTokens.remove(token)
            needsReverifyProductType.remove(token)
        }
        return true
    }

    /** Records a Play purchases query answer: only an OK answer consumes snapshot-dependent work. */
    internal fun onQueryPurchasesResponse(productType: String, responseOk: Boolean): Boolean =
        responseOk && consumeSnapshotDependentWork(productType)

    /** Clears retry bookkeeping for a token that reached a terminal verdict. */
    fun clearVerificationRetryState(purchaseToken: String) {
        verificationAttempts.remove(purchaseToken)
        verificationNextRetryAtMs.remove(purchaseToken)
        verificationNextRetryAtElapsedMs.remove(purchaseToken)
        ackAttempts.remove(purchaseToken)
        ackNextRetryAtMs.remove(purchaseToken)
        ackNextRetryAtElapsedMs.remove(purchaseToken)
        ackSentAtMs.remove(purchaseToken)
        ackSentAtElapsedMs.remove(purchaseToken)
    }

    /**
     * True when a scheduled in-process retry for [purchaseToken] is due at [now]: the token
     * was not authoritatively rejected, no verification is in flight, and its retry time
     * has arrived. Does not mutate state.
     */
    internal fun shouldRetryVerification(purchaseToken: String, now: Long = nowMs()): Boolean {
        if (purchaseToken.isBlank() || isRejectedToken(purchaseToken)) return false
        if (verificationRequestedTokens.contains(purchaseToken)) return false
        val wallDue = verificationNextRetryAtMs[purchaseToken]
        val elapsedDue = verificationNextRetryAtElapsedMs[purchaseToken]
        if (wallDue == null && elapsedDue == null) return false
        val dueByWall = wallDue != null && now >= wallDue
        val dueByElapsed = elapsedDue != null && elapsedMs() >= elapsedDue
        return dueByWall || dueByElapsed
    }

    /**
     * Claims a due retry for [purchaseToken] (re-adds it to the in-flight set). Returns
     * false when [shouldRetryVerification] is false, so a verified/rejected/pruned token is
     * skipped instead of re-verified.
     */
    internal fun beginVerificationRetry(purchaseToken: String, now: Long = nowMs()): Boolean {
        if (!shouldRetryVerification(purchaseToken, now)) return false
        if (!verificationRequestedTokens.add(purchaseToken)) return false
        verificationNextRetryAtMs.remove(purchaseToken)
        verificationNextRetryAtElapsedMs.remove(purchaseToken)
        return true
    }

    /** Persists the hash-only, account-scoped rejection record for [purchaseToken]. */
    private fun rememberRejectedToken(purchaseToken: String, sku: String, now: Long) {
        synchronized(rejectedTokenLock) {
            var changed = pruneExpiredRejectedTokens(now)
            if (sku.isNotBlank()) {
                val account = currentAccountScope()
                val tokenHash = hashPurchaseToken(purchaseToken)
                rejectedTokenRecords["$account|$tokenHash"] =
                    RejectedTokenRecord(tokenHash, sku, now, account)
                changed = true
            }
            if (changed) persistRejectedTokenRecords()
        }
    }

    /** Loads the persisted hash-only rejection records; malformed/legacy entries are ignored. */
    private fun loadRejectedTokenRecords(): ConcurrentHashMap<String, RejectedTokenRecord> {
        val loaded = ConcurrentHashMap<String, RejectedTokenRecord>()
        val raw = prefs.getString(KEY_REJECTED_PURCHASE_TOKENS, null) ?: return loaded
        try {
            val array = JSONArray(raw)
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val hash = obj.optString("hash", "")
                val account = obj.optString("account", "").trim()
                val sku = obj.optString("sku", "")
                val rejectedAt = obj.optLong("rejectedAtMs", 0L)
                if (!TOKEN_HASH_PATTERN.matches(hash) || account.isBlank() || sku.isBlank() || rejectedAt <= 0L) continue
                loaded["$account|$hash"] = RejectedTokenRecord(hash, sku, rejectedAt, account)
            }
        } catch (_: Exception) {
            // Corrupt payload: start empty rather than block billing state.
        }
        return loaded
    }

    /** Rewrites the hash-only rejection records (key removed when nothing is tracked). */
    private fun persistRejectedTokenRecords() {
        try {
            if (rejectedTokenRecords.isEmpty()) {
                prefs.edit().remove(KEY_REJECTED_PURCHASE_TOKENS).apply()
                return
            }
            val array = JSONArray()
            for ((_, record) in rejectedTokenRecords.toSortedMap()) {
                array.put(
                    JSONObject()
                        .put("hash", record.tokenHash)
                        .put("account", record.account)
                        .put("sku", record.sku)
                        .put("rejectedAtMs", record.rejectedAtMs)
                )
            }
            prefs.edit().putString(KEY_REJECTED_PURCHASE_TOKENS, array.toString()).apply()
        } catch (_: Exception) {}
    }

    /** Drops rejection records past the retention window; true when any were removed. */
    private fun pruneExpiredRejectedTokens(now: Long): Boolean {
        val expiredKeys = mutableSetOf<String>()
        val iterator = rejectedTokenRecords.entries.iterator()
        while (iterator.hasNext()) {
            val (key, record) = iterator.next()
            if (now - record.rejectedAtMs > REJECTED_TOKEN_RETENTION_MS) {
                iterator.remove()
                expiredKeys += key
            }
        }
        if (expiredKeys.isEmpty()) return false
        val tokens = rejectedTokens.entries.iterator()
        while (tokens.hasNext()) {
            val (token, accounts) = tokens.next()
            val hash = hashPurchaseToken(token)
            accounts.removeAll { account -> "$account|$hash" in expiredKeys }
            if (accounts.isEmpty()) tokens.remove()
        }
        return true
    }

    /**
     * Drops tracked tokens for purchases Play no longer reports for [productType] so the
     * acknowledgement/verification/rejection sets stay bounded to live purchases. The
     * subscriptions and in-app queries return disjoint purchase sets, so each result only
     * prunes tokens of its own product type. Persisted rejection records have no raw token
     * after a restart, so they are matched by their stored hashes.
     *
     * [queryStartedAt] is captured when the Play query was issued: a rejection recorded at
     * or after it (less [REJECTED_PRUNE_GUARD_MS] of clock guard) cannot be part of that
     * answer, so a stale result must not erase a fresh rejection. The same guard applies to
     * the in-memory tracking sets: a token first tracked at/after (queryStartedAt - guard)
     * arrived after the answer was computed and is not pruned either.
     */
    internal fun pruneTrackingAfterQuery(
        productType: String,
        presentTokens: Set<String>,
        queryStartedAt: Long = nowMs()
    ) {
        val pruneCutoff = queryStartedAt - REJECTED_PRUNE_GUARD_MS
        val iterator = trackedSkuByToken.entries.iterator()
        while (iterator.hasNext()) {
            val (token, sku) = iterator.next()
            if (productTypeForSku(sku) != productType) continue
            if (token in presentTokens) continue
            // Tracked at/after the guard cutoff: the query answer was computed before this
            // token existed, so it is stale evidence about the token, not a replacement.
            val trackedAt = trackedAtByToken[token]
            if (trackedAt != null && trackedAt >= pruneCutoff) continue
            iterator.remove()
            trackedAtByToken.remove(token)
            pendingAckTokens.remove(token)
            verificationRequestedTokens.remove(token)
            verifiedTokens.remove(token)
            clearSnapshotDependentWorkFor(token)
            rejectedTokens.remove(token)
            verificationAttempts.remove(token)
            verificationNextRetryAtMs.remove(token)
            verificationNextRetryAtElapsedMs.remove(token)
            ackAttempts.remove(token)
            ackNextRetryAtMs.remove(token)
            ackNextRetryAtElapsedMs.remove(token)
            ackSentAtMs.remove(token)
            ackSentAtElapsedMs.remove(token)
        }
        val presentHashes = presentTokens.mapTo(HashSet()) { hashPurchaseToken(it) }
        val account = currentAccountScope()
        synchronized(rejectedTokenLock) {
            var changed = pruneExpiredRejectedTokens(nowMs())
            val records = rejectedTokenRecords.entries.iterator()
            while (records.hasNext()) {
                val (_, record) = records.next()
                // Only the current account's Play answer is evidence about its own rejections.
                if (record.account != account) continue
                if (productTypeForSku(record.sku) != productType) continue
                if (record.tokenHash in presentHashes) continue
                if (record.rejectedAtMs >= pruneCutoff) continue
                records.remove()
                val tokenEntries = rejectedTokens.entries.iterator()
                while (tokenEntries.hasNext()) {
                    val (token, scopes) = tokenEntries.next()
                    if (hashPurchaseToken(token) != record.tokenHash) continue
                    scopes.remove(account)
                    if (scopes.isEmpty()) tokenEntries.remove()
                }
                changed = true
            }
            if (changed) persistRejectedTokenRecords()
        }
    }

    internal fun productTypeForSku(sku: String): String =
        if (sku == SKU_AD_FREE) PRODUCT_TYPE_INAPP else PRODUCT_TYPE_SUBS

    /**
     * Applies a tier once the caller has a legitimate reason to do so: a purchase
     * reported by Play, or an explicitly DEBUG-only simulation. Private so that UI
     * code cannot hand out paid entitlements directly.
     */
    private fun applyTier(tier: SubscriptionTier, preserveOneTimeAdFree: Boolean) {
        val isOneTimeAdFree = when {
            tier == SubscriptionTier.AD_FREE -> true
            preserveOneTimeAdFree -> _hasOneTimeAdFree.value
            else -> false
        }
        _hasOneTimeAdFree.value = isOneTimeAdFree

        prefs.edit()
            .putString(KEY_SUBSCRIPTION_TIER, tier.name)
            .putString(KEY_PAYMENT_STATUS, PaymentStatus.ACTIVE.name)
            .putBoolean(KEY_ONE_TIME_AD_FREE, isOneTimeAdFree)
            .putBoolean(KEY_IS_PRO, tier == SubscriptionTier.INDIVIDUAL_PRO || tier == SubscriptionTier.ENTERPRISE)
            .apply()

        _currentTier.value = tier
        _paymentStatus.value = PaymentStatus.ACTIVE
        recalculateEntitlements()
    }

    /**
     * True when this release build holds a recurring subscription in good standing. Play
     * owns that subscription: it is cancelled or changed in Google Play, never cleared by
     * a local "Standard Free" selection.
     */
    val hasLiveRecurringSubscription: Boolean
        get() = !debugMode &&
            (_currentTier.value == SubscriptionTier.INDIVIDUAL_PRO || _currentTier.value == SubscriptionTier.ENTERPRISE) &&
            _paymentStatus.value.isGoodStanding

    /**
     * Host-facing tier change. In release builds this may only reset to FREE (cancel /
     * refund flows) and never for a live recurring subscriber; paid tiers are granted
     * exclusively through [handleValidPurchase]. DEBUG keeps the old simulation behaviour
     * so local testing still works.
     */
    fun setTier(tier: SubscriptionTier, preserveOneTimeAdFree: Boolean = true) {
        if (!debugMode && tier != SubscriptionTier.FREE) {
            Log.w(TAG, "Ignoring release-build request to set paid tier directly: $tier")
            return
        }
        if (tier == SubscriptionTier.FREE && hasLiveRecurringSubscription) {
            Log.w(TAG, "Ignoring release-build request to downgrade a live recurring subscription locally")
            return
        }
        applyTier(tier, preserveOneTimeAdFree)
    }

    /**
     * Host-facing seat change for DEBUG simulations only. In release the seat count comes
     * from the signed authorization snapshot, via [syncSeatsFromAuthority].
     */
    fun setEnterpriseSeats(seats: Int) {
        if (!debugMode) {
            Log.w(TAG, "Ignoring release-build request to set enterprise seats directly")
            return
        }
        syncSeatsFromAuthority(seats)
    }

    /**
     * Authoritative seat count from the signed server snapshot or a Play purchase. Not
     * gated by debug mode: this is the only way seats change outside test builds.
     */
    fun syncSeatsFromAuthority(seats: Int) {
        val count = seats.coerceIn(1, MAX_ENTERPRISE_SEATS)
        prefs.edit().putInt(KEY_ENTERPRISE_SEATS, count).apply()
        _enterpriseSeats.value = count
    }

    /**
     * Rolls back a locally applied paid subscription grant when Play purchase verification
     * could not be confirmed by the authorization server (fail-closed). The lifetime Ad-Free
     * license is preserved: it is a separate one-time entitlement, so the effective tier
     * falls back to AD_FREE while it is owned. The signed snapshot or the next Play purchase
     * query restores any legitimate subscription.
     */
    fun revertUnverifiedPurchase() {
        applyTier(SubscriptionTier.FREE, preserveOneTimeAdFree = true)
    }

    fun getEnterpriseMonthlyPriceFormatted(seats: Int = _enterpriseSeats.value): String {
        val total = seats * 0.50f
        return String.format(java.util.Locale.US, "$%.2f/mo", total)
    }

    fun setProStatus(isPro: Boolean) {
        if (!debugMode) return
        setTier(if (isPro) SubscriptionTier.INDIVIDUAL_PRO else SubscriptionTier.FREE)
    }

    // --- Self-Service Lifecycle Methods ---

    fun cancelSubscription() {
        if (_currentTier.value == SubscriptionTier.AD_FREE || _currentTier.value == SubscriptionTier.FREE) {
            setTier(SubscriptionTier.FREE)
            return
        }
        // A live recurring subscription is cancelled in Google Play, never locally: Play
        // keeps billing it until it is cancelled there. Play reconciliation revokes it via
        // markPaymentFailed() once Play reports it gone.
        if (hasLiveRecurringSubscription) {
            Log.w(TAG, "Ignoring release-build request to cancel a live recurring Play subscription locally")
            return
        }
        prefs.edit()
            .putString(KEY_PAYMENT_STATUS, PaymentStatus.CANCELLED.name)
            .apply()
        _paymentStatus.value = PaymentStatus.CANCELLED
        recalculateEntitlements()
    }

    fun markPaymentFailed() {
        if (_currentTier.value == SubscriptionTier.AD_FREE || _currentTier.value == SubscriptionTier.FREE) {
            setTier(SubscriptionTier.FREE)
            return
        }
        prefs.edit()
            .putString(KEY_PAYMENT_STATUS, PaymentStatus.PAYMENT_FAILED.name)
            .apply()
        _paymentStatus.value = PaymentStatus.PAYMENT_FAILED
        recalculateEntitlements()
    }

    /**
     * "Retry / pay outstanding balance". In release this must re-check Play rather than
     * restoring good standing locally, otherwise a cancelled subscription regains all
     * paid entitlements with a single button press. DEBUG keeps the simulation path.
     */
    fun reactivateSubscription() {
        if (!debugMode) {
            queryPurchases()
            return
        }
        prefs.edit().putString(KEY_PAYMENT_STATUS, PaymentStatus.ACTIVE.name).apply()
        _paymentStatus.value = PaymentStatus.ACTIVE
        recalculateEntitlements()
    }

    /**
     * Wipes every per-account billing artifact from this device on sign-out or when the
     * signed-in account changes: tier/payment status, lifetime ad-free flag, seats, the
     * encrypted team roster, company OAuth / webhook configuration, stored purchase-token
     * rejections and all in-flight purchase verification / acknowledgement work. App-global
     * preferences (theme etc.), the local equipment/inspection database and the inspector
     * profile row are deliberately NOT touched: they are device-local data shared by whoever
     * uses this device, not account billing state, and the app has no per-account data
     * separation for them.
     */
    fun resetAccountState() {
        try {
            prefs.edit()
                .remove(KEY_SUBSCRIPTION_TIER)
                .remove(KEY_PAYMENT_STATUS)
                .remove(KEY_ONE_TIME_AD_FREE)
                .remove(KEY_IS_PRO)
                .remove(KEY_ENTERPRISE_SEATS)
                .remove(KEY_LEGACY_PURCHASE_TOKEN)
                .remove(KEY_REJECTED_PURCHASE_TOKENS)
                .remove(KEY_TEAM_MEMBERS)
                .remove(KEY_COMPANY_NAME)
                .remove(KEY_COMPANY_DOMAIN)
                .remove(KEY_COMPANY_PROVIDER)
                .remove(KEY_COMPANY_TENANT)
                .remove(KEY_COMPANY_CLIENT_ID)
                .remove(KEY_COMPANY_SSO_URL)
                .remove(KEY_COMPANY_ENFORCE_DOMAIN)
                .remove(KEY_COMPANY_IS_CONFIGURED)
                .remove(KEY_COMPANY_WEBHOOK_URL)
                .remove(KEY_COMPANY_WEBHOOK_SECRET)
                .remove(KEY_COMPANY_WEBHOOK_AUTO)
                .remove(KEY_COMPANY_DRIVE_URI)
                .remove(KEY_COMPANY_DRIVE_NAME)
                .remove(KEY_COMPANY_DRIVE_AUTO)
                .apply()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to clear persisted account billing state", e)
        }
        // Per-account sync artifacts (endpoint/outbox/pending backup + dedicated sync token)
        // must not carry over to the next account on this device.
        try {
            context?.let { SyncAccountState.clearAll(it) }
            secureStorage?.setSyncToken(null)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to clear per-account sync state", e)
        }
        _currentTier.value = SubscriptionTier.FREE
        _paymentStatus.value = PaymentStatus.ACTIVE
        _enterpriseSeats.value = DEFAULT_ENTERPRISE_SEATS
        _hasOneTimeAdFree.value = false
        _companyOAuthConfig.value = CompanyOAuthConfig()
        _teamMembers.value = emptyList()
        synchronized(rejectedTokenLock) { rejectedTokenRecords.clear() }
        rejectedTokens.clear()
        verifiedTokens.clear()
        verificationRequestedTokens.clear()
        pendingAckTokens.clear()
        missingSnapshotTokens.clear()
        missingSnapshotProductType.clear()
        needsReverifyTokens.clear()
        needsReverifyProductType.clear()
        verificationAttempts.clear()
        verificationNextRetryAtMs.clear()
        verificationNextRetryAtElapsedMs.clear()
        ackAttempts.clear()
        ackNextRetryAtMs.clear()
        ackNextRetryAtElapsedMs.clear()
        ackSentAtMs.clear()
        ackSentAtElapsedMs.clear()
        trackedSkuByToken.clear()
        trackedAtByToken.clear()
        recalculateEntitlements()
    }

    fun saveCompanyOAuthConfig(config: CompanyOAuthConfig) {
        val secretToStore = if (config.webhookSecret.isBlank()) {
            ""
        } else {
            secureStorage?.encryptString(config.webhookSecret) ?: config.webhookSecret
        }
        prefs.edit()
            .putString(KEY_COMPANY_NAME, config.companyName)
            .putString(KEY_COMPANY_DOMAIN, config.corporateDomain)
            .putString(KEY_COMPANY_PROVIDER, config.provider.name)
            .putString(KEY_COMPANY_TENANT, config.tenantIdOrDomain)
            .putString(KEY_COMPANY_CLIENT_ID, config.clientId)
            .putString(KEY_COMPANY_SSO_URL, config.ssoEntryPointUrl)
            .putBoolean(KEY_COMPANY_ENFORCE_DOMAIN, config.enforceDomainRestriction)
            .putBoolean(KEY_COMPANY_IS_CONFIGURED, config.isConfigured)
            .putString(KEY_COMPANY_WEBHOOK_URL, config.webhookUrl)
            .putString(KEY_COMPANY_WEBHOOK_SECRET, secretToStore)
            .putBoolean(KEY_COMPANY_WEBHOOK_AUTO, config.webhookAutoDispatch)
            .putString(KEY_COMPANY_DRIVE_URI, config.cloudDriveFolderUri)
            .putString(KEY_COMPANY_DRIVE_NAME, config.cloudDriveFolderName)
            .putBoolean(KEY_COMPANY_DRIVE_AUTO, config.cloudDriveAutoBackup)
            .apply()

        _companyOAuthConfig.value = config
    }

    fun saveTeamMembersToPrefs(members: List<TeamMember>) {
        val array = JSONArray()
        members.forEach { m ->
            val obj = JSONObject().apply {
                put("id", m.id)
                put("email", m.email)
                put("name", m.name)
                put("role", m.role.name)
                put("addedEpochMs", m.addedEpochMs)
                put("isActive", m.isActive)
            }
            array.put(obj)
        }
        val rosterJson = array.toString()
        val rosterToStore = if (rosterJson.isBlank()) rosterJson else (secureStorage?.encryptString(rosterJson) ?: rosterJson)
        prefs.edit().putString(KEY_TEAM_MEMBERS, rosterToStore).apply()
        _teamMembers.value = members
    }

    fun addTeamMember(email: String, name: String, role: UserRole): Result<TeamMember> {
        val cleanEmail = email.trim()
        val cleanName = name.trim()
        if (!cleanEmail.contains("@") || !cleanEmail.contains(".")) {
            return Result.failure(IllegalArgumentException("Please enter a valid corporate email address."))
        }

        val currentList = _teamMembers.value
        if (currentList.any { it.email.equals(cleanEmail, ignoreCase = true) }) {
            return Result.failure(IllegalArgumentException("A team member with email '$cleanEmail' already exists in the company roster."))
        }

        val activeCount = currentList.count { it.isActive }
        if (activeCount >= _enterpriseSeats.value) {
            return Result.failure(IllegalStateException("Seat limit reached ($activeCount / ${_enterpriseSeats.value} seats allocated). Please expand company seats ($0.50/seat/mo) to add more members."))
        }

        val newMember = TeamMember(
            id = UUID.randomUUID().toString(),
            email = cleanEmail,
            name = cleanName,
            role = role,
            addedEpochMs = System.currentTimeMillis(),
            isActive = true
        )

        val updated = currentList + newMember
        saveTeamMembersToPrefs(updated)
        return Result.success(newMember)
    }

    fun updateTeamMember(id: String, email: String, name: String, role: UserRole, isActive: Boolean): Result<TeamMember> {
        val cleanEmail = email.trim()
        val cleanName = name.trim()
        if (!cleanEmail.contains("@") || !cleanEmail.contains(".")) {
            return Result.failure(IllegalArgumentException("Please enter a valid corporate email address."))
        }

        val currentList = _teamMembers.value
        val existing = currentList.find { it.id == id }
            ?: return Result.failure(NoSuchElementException("Team member not found."))

        if (currentList.any { it.id != id && it.email.equals(cleanEmail, ignoreCase = true) }) {
            return Result.failure(IllegalArgumentException("Another team member is already assigned to email '$cleanEmail'."))
        }

        if (isActive && !existing.isActive) {
            val activeCount = currentList.count { it.isActive }
            if (activeCount >= _enterpriseSeats.value) {
                return Result.failure(IllegalStateException("Cannot activate member: all ${_enterpriseSeats.value} seats are currently allocated. Please expand company seats first."))
            }
        }

        val updatedMember = existing.copy(
            email = cleanEmail,
            name = cleanName,
            role = role,
            isActive = isActive
        )

        val updatedList = currentList.map { if (it.id == id) updatedMember else it }
        saveTeamMembersToPrefs(updatedList)
        return Result.success(updatedMember)
    }

    fun removeTeamMember(id: String): Result<Boolean> {
        val currentList = _teamMembers.value
        val exists = currentList.any { it.id == id }
        if (!exists) {
            return Result.failure(NoSuchElementException("Team member not found."))
        }

        val updatedList = currentList.filterNot { it.id == id }
        saveTeamMembersToPrefs(updatedList)
        return Result.success(true)
    }

    fun getUsedSeatsCount(): Int = _teamMembers.value.count { it.isActive }

    fun canAddTeamMember(): Boolean = getUsedSeatsCount() < _enterpriseSeats.value

    fun getTeamMemberByEmail(email: String): TeamMember? {
        return _teamMembers.value.find { it.email.equals(email.trim(), ignoreCase = true) }
    }

    fun toggleProStatusForTesting() {
        if (!debugMode) return
        val next = when (_currentTier.value) {
            SubscriptionTier.FREE -> SubscriptionTier.AD_FREE
            SubscriptionTier.AD_FREE -> SubscriptionTier.INDIVIDUAL_PRO
            SubscriptionTier.INDIVIDUAL_PRO -> SubscriptionTier.ENTERPRISE
            SubscriptionTier.ENTERPRISE -> SubscriptionTier.FREE
        }
        setTier(next)
    }

    companion object {
        /** PurchaseFlowResult code used when the server authoritatively rejects a purchase. */
        const val PURCHASE_FLOW_VERIFICATION_REJECTED = -1001
        private const val TAG = "BillingRepository"
        private const val MAX_RECONNECT_ATTEMPTS = 5
        private const val MAX_ENTERPRISE_SEATS = 100_000
        private const val DEFAULT_ENTERPRISE_SEATS = 5
        private const val PRODUCT_TYPE_SUBS = "subs"
        private const val PRODUCT_TYPE_INAPP = "inapp"
        private const val ANONYMOUS_ACCOUNT = "anon"

        /**
         * Play acknowledgement deferral: only release builds configured with the
         * authorization server wait for a server verdict before acknowledging. Debug builds
         * acknowledge immediately (Play auto-refunds purchases left unacknowledged after
         * three days, and a signed-out debug tester never reaches a server verdict).
         */
        internal fun defaultDeferAcknowledgement(
            debugBuild: Boolean = BuildConfig.DEBUG,
            serverConfigured: Boolean = ServerAuthorization.isConfigured,
            testControlsEnabled: Boolean = TestControls.isEnabled
        ): Boolean = !debugBuild && serverConfigured && !testControlsEnabled

        const val SKU_AD_FREE = "safetylog_adfree_299"
        const val SKU_INDIVIDUAL_PRO = "safetylog_pro_monthly_99"
        const val SKU_ENTERPRISE_SEAT = "safetylog_enterprise_monthly_seat"

        /**
         * Returns the highest-priority recognised SKU in a Play purchase, or null when
         * none of the product IDs is one this app sells.
         */
        internal fun recognizedSku(products: List<String>): String? = when {
            products.contains(SKU_ENTERPRISE_SEAT) -> SKU_ENTERPRISE_SEAT
            products.contains(SKU_INDIVIDUAL_PRO) -> SKU_INDIVIDUAL_PRO
            products.contains(SKU_AD_FREE) -> SKU_AD_FREE
            else -> null
        }

        /** Pure mapping from a recognised purchase to its Play acknowledgement plan. */
        internal fun acknowledgementPlan(
            recognizedSku: String?,
            alreadyAcknowledged: Boolean,
            deferUntilVerified: Boolean
        ): AcknowledgementPlan = when {
            recognizedSku == null || alreadyAcknowledged -> AcknowledgementPlan.DO_NOT_ACKNOWLEDGE
            deferUntilVerified -> AcknowledgementPlan.DEFER_UNTIL_VERIFIED
            else -> AcknowledgementPlan.ACKNOWLEDGE_NOW
        }

        /**
         * Stable obfuscated account identifier for Play Billing (server contract):
         * lowercase hex SHA-256 of the trimmed, lowercased email. 64 chars, the Play limit.
         */
        fun obfuscatedAccountId(email: String): String {
            val digest = java.security.MessageDigest.getInstance("SHA-256")
                .digest(email.trim().lowercase().toByteArray(Charsets.UTF_8))
            return digest.joinToString("") { String.format("%02x", it) }
        }

        /**
         * SHA-256 (lowercase hex) of a purchase token. Only this hash is persisted for a
         * server-rejected purchase; the raw token never leaves the process.
         */
        internal fun hashPurchaseToken(purchaseToken: String): String {
            val digest = java.security.MessageDigest.getInstance("SHA-256")
                .digest(purchaseToken.toByteArray(Charsets.UTF_8))
            return digest.joinToString("") { String.format(java.util.Locale.US, "%02x", it) }
        }

        /** Rejected-token retention: Play auto-refunds an unacknowledged purchase well before this. */
        private const val REJECTED_TOKEN_RETENTION_MS = 7L * 24 * 60 * 60 * 1000
        private val TOKEN_HASH_PATTERN = Regex("^[0-9a-f]{64}$")

        /**
         * In-process re-verification delays after an inconclusive (KEEP) verdict: up to
         * [verificationRetryDelayMs] attempts, so a transient outage is retried without
         * looping forever on a permanently inconclusive answer.
         */
        private val VERIFICATION_RETRY_DELAYS_MS = longArrayOf(30_000L, 2L * 60_000L, 5L * 60_000L)

        /** Delay before attempt [attempt] (1-based) after an inconclusive verdict, or null when spent. */
        internal fun verificationRetryDelayMs(attempt: Int): Long? =
            VERIFICATION_RETRY_DELAYS_MS.getOrNull(attempt - 1)

        /**
         * Guard for pruning persisted rejection records from a Play query result: a record
         * rejected at/after (queryStart - guard) cannot be represented in that answer, so a
         * stale response must never erase it.
         */
        internal const val REJECTED_PRUNE_GUARD_MS = 60_000L

        /**
         * How long a sent Play acknowledgement may go without a callback before the retry
         * path re-sends it (a disconnect mid-call drops the callback and would otherwise
         * leave the purchase unacknowledged until Play auto-refunds it).
         */
        internal const val ACK_CALLBACK_TIMEOUT_MS = 60_000L

        private const val KEY_IS_PRO = "is_pro_subscriber"
        private const val KEY_SUBSCRIPTION_TIER = "safetylog_active_tier"
        private const val KEY_PAYMENT_STATUS = "safetylog_payment_status"
        private const val KEY_ONE_TIME_AD_FREE = "safetylog_one_time_ad_free"
        private const val KEY_ENTERPRISE_SEATS = "safetylog_enterprise_seats"
        // Write-only legacy key: raw Play purchase token used to be stored in plaintext prefs.
        private const val KEY_LEGACY_PURCHASE_TOKEN = "safetylog_active_purchase_token"
        private const val KEY_REJECTED_PURCHASE_TOKENS = "safetylog_rejected_purchase_tokens"
        private const val KEY_TEAM_MEMBERS = "safetylog_team_members"

        private const val KEY_COMPANY_NAME = "safetylog_company_name"
        private const val KEY_COMPANY_DOMAIN = "safetylog_company_domain"
        private const val KEY_COMPANY_PROVIDER = "safetylog_company_provider"
        private const val KEY_COMPANY_TENANT = "safetylog_company_tenant"
        private const val KEY_COMPANY_CLIENT_ID = "safetylog_company_client_id"
        private const val KEY_COMPANY_SSO_URL = "safetylog_company_sso_url"
        private const val KEY_COMPANY_ENFORCE_DOMAIN = "safetylog_company_enforce_domain"
        private const val KEY_COMPANY_IS_CONFIGURED = "safetylog_company_is_configured"
        private const val KEY_COMPANY_WEBHOOK_URL = "safetylog_company_webhook_url"
        private const val KEY_COMPANY_WEBHOOK_SECRET = "safetylog_company_webhook_secret"
        private const val KEY_COMPANY_WEBHOOK_AUTO = "safetylog_company_webhook_auto"
        private const val KEY_COMPANY_DRIVE_URI = "safetylog_company_drive_uri"
        private const val KEY_COMPANY_DRIVE_NAME = "safetylog_company_drive_name"
        private const val KEY_COMPANY_DRIVE_AUTO = "safetylog_company_drive_auto"

        fun calculateEffectiveTier(
            tier: SubscriptionTier,
            status: PaymentStatus,
            oneTimeAdFree: Boolean
        ): SubscriptionTier {
            if (tier == SubscriptionTier.FREE) {
                return if (oneTimeAdFree) SubscriptionTier.AD_FREE else SubscriptionTier.FREE
            }
            if (tier == SubscriptionTier.AD_FREE) {
                return SubscriptionTier.AD_FREE
            }
            // Recurring subscription tiers (INDIVIDUAL_PRO, ENTERPRISE):
            return if (status.isGoodStanding) {
                tier
            } else {
                // Subscription cancelled or payment failed -> lock back to Free usage!
                if (oneTimeAdFree) SubscriptionTier.AD_FREE else SubscriptionTier.FREE
            }
        }
    }
}
