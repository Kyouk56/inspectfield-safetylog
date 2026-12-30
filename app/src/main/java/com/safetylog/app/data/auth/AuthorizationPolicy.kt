package com.safetylog.app.data.auth

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.flow

/**
 * Pure policy for privileged actions and entitlements. Kept free of Android/BuildConfig
 * dependencies so the rules can be unit tested directly.
 *
 * Cached-signed-snapshot rule shared by every screen:
 *  - a signed snapshot is the last decision the server issued for this account, so it
 *    drives read-only role and entitlement display/enforcement even after it expires —
 *    but the offline grace is bounded: a snapshot is only authoritative until
 *    [OFFLINE_GRACE_SECONDS] after its own expiry;
 *  - within that grace it can grant ad-free / Pro, but it never hides a local paid grant;
 *  - with no snapshot, or once the grace has passed, the snapshot is stale and the local
 *    rule decides again (a server-configured release build still only grants elevated
 *    roles through a signed decision);
 *  - separately, when the server rejected the session (repeated 401s on auto-refresh)
 *    nothing local is trusted AT ALL: Pro/sharing/ad-free are false and the role is USER
 *    until a successful sign-in stores a new snapshot;
 *  - only privileged mutations additionally require an unexpired snapshot plus
 *    connectivity ([privilegedActionAllowed]).
 */
object AuthorizationPolicy {

    /**
     * Offline grace after a snapshot's own expiry until which it stays authoritative for
     * role / entitlement / ad-free decisions. 24h covers an offline shift or flight while
     * still bounding how long a revoked/expired server decision can outlive its TTL.
     */
    const val OFFLINE_GRACE_SECONDS: Long = 24L * 3600

    /** Default cadence of [graceTickFlow]: a minute is fine-grained enough for a 24h window. */
    const val GRACE_TICK_INTERVAL_MS: Long = 60_000L

    /** Epoch seconds; overridable in helpers so the grace boundary is testable. */
    fun currentEpochSeconds(): Long = System.currentTimeMillis() / 1000L

    /**
     * Emits the current epoch seconds, then again every [intervalMs]. Screens that hold a
     * grace evaluation in cached state collect this so the [OFFLINE_GRACE_SECONDS] boundary
     * is re-checked even when no other observable state changes. Cancellation-safe: the
     * loop ends when the collector is cancelled.
     */
    fun graceTickFlow(
        intervalMs: Long = GRACE_TICK_INTERVAL_MS,
        nowEpochSeconds: () -> Long = { currentEpochSeconds() }
    ): Flow<Long> = flow {
        require(intervalMs > 0L) { "graceTickFlow interval must be positive" }
        while (true) {
            emit(nowEpochSeconds())
            delay(intervalMs)
        }
    }

    /**
     * Like [graceTickFlow] but only ticks while [snapshotFlow] reports a snapshot: with no
     * snapshot there is no bounded grace to expire, so the flow emits once and then waits
     * for a snapshot instead of waking every collector on a timer. Once a snapshot exists
     * it emits every [intervalMs] (and immediately on a snapshot change) until the
     * snapshot disappears. Cancellation-safe: the loop ends when the collector is
     * cancelled.
     */
    fun graceTickFlowWhenActive(
        snapshotFlow: Flow<Any?>,
        intervalMs: Long = GRACE_TICK_INTERVAL_MS,
        nowEpochSeconds: () -> Long = { currentEpochSeconds() }
    ): Flow<Long> = channelFlow {
        require(intervalMs > 0L) { "graceTickFlowWhenActive interval must be positive" }
        snapshotFlow.collectLatest { snapshot ->
            if (snapshot == null) {
                send(nowEpochSeconds())
            } else {
                while (true) {
                    send(nowEpochSeconds())
                    delay(intervalMs)
                }
            }
        }
    }

    /**
     * A privileged mutation is allowed only when:
     *  - this is a test/debug build with no server configured (local fallback), or
     *  - a server is configured, the device is online, and a valid signed snapshot exists.
     *
     * Read-only UI does not use this gate; it may render from the cached snapshot offline.
     */
    fun privilegedActionAllowed(
        serverConfigured: Boolean,
        hasSignedSnapshot: Boolean,
        snapshotExpired: Boolean,
        online: Boolean,
        localFallbackAllowed: Boolean,
        verifiedOwnerFallback: Boolean = false,
        sessionRejected: Boolean = false
    ): Boolean {
        // A server-rejected session trusts nothing local: all mutations fail closed.
        if (sessionRejected) return false
        if (localFallbackAllowed) return true
        // Verified owner (allowlisted email via Google or server-verified email sign-in):
        // keeps local equipment management usable when no fresh server snapshot is available
        // (e.g. after an update or offline while a stale snapshot is being refreshed). This
        // is an intentional local-equipment-only exception and ONLY applies in a
        // server-configured build: it skips the fresh-snapshot and connectivity requirement
        // for on-device asset CRUD. Server-side mutations (billing, team roster, OAuth
        // config, package import quota) never pass this flag.
        if (verifiedOwnerFallback && serverConfigured) return true
        if (!serverConfigured) return false
        if (!online) return false
        if (!hasSignedSnapshot) return false
        return !snapshotExpired
    }

    /**
     * Release role preview: an in-memory override may only LOWER privilege (same or higher
     * ordinal = equal or lower privilege); it can never escalate above the authoritative
     * role. Null restores the authoritative role.
     */
    fun resolvePreviewRole(authoritativeRole: UserRole, previewOverride: UserRole?): UserRole =
        previewOverride?.takeIf { it.ordinal >= authoritativeRole.ordinal } ?: authoritativeRole

    /**
     * Authoritative role resolution shared by the dashboard and tests.
     *
     * Rules:
     *  - a rejected server session trusts nothing local -> USER until re-sign-in;
     *  - an authoritative signed snapshot always wins;
     *  - test builds keep the local/sanitized role fallback;
     *  - release builds default a verified owner (allowlisted email via Google or
     *    server-verified email sign-in) to OWNER even without an authoritative snapshot.
     *    The verified-owner fallback requires a server-configured build (the shipped
     *    release always is); every other account fails closed to USER, including
     *    non-server release builds and self-declared sandbox/demo/SSO emails.
     */
    fun resolveAuthoritativeRole(
        testControlsEnabled: Boolean,
        serverConfigured: Boolean,
        sessionRejected: Boolean,
        authoritativeSnapshotRole: UserRole?,
        authEmail: String?,
        authProvider: AuthProvider?,
        localRole: UserRole
    ): UserRole {
        if (sessionRejected) return UserRole.USER
        if (authoritativeSnapshotRole != null) return authoritativeSnapshotRole
        if (testControlsEnabled) return AuthorizationConfig.sanitizeRole(localRole, authEmail)
        if (AuthorizationConfig.isVerifiedOwner(authEmail, authProvider, serverConfigured)) return UserRole.OWNER
        // Release builds without an authoritative snapshot fail closed: a non-server
        // build never trusts local/roster-derived roles, and roster/local roles cannot
        // elevate in server-configured builds either.
        return UserRole.USER
    }

    /**
     * The signed snapshot that may drive an entitlement decision: present, issued by the
     * configured server, and no more than [OFFLINE_GRACE_SECONDS] past its own expiry.
     * Within that grace an offline paid subscriber keeps their server-issued entitlement
     * while the auto-refresh loop is catching up; past it the snapshot is stale and the
     * local rule decides again. Privileged mutations still require an unexpired snapshot
     * and connectivity ([privilegedActionAllowed]).
     */
    fun cachedAuthoritativeSnapshot(
        serverConfigured: Boolean,
        snapshot: AuthorizationSnapshot?,
        nowEpochSeconds: Long = currentEpochSeconds()
    ): AuthorizationSnapshot? {
        if (!serverConfigured) return null
        val candidate = snapshot ?: return null
        return candidate.takeIf {
            nowEpochSeconds <= it.expiresAtEpochSeconds + OFFLINE_GRACE_SECONDS
        }
    }

    /**
     * Snapshot-derived fields the dashboard shows. `authoritative` is true only while the
     * signed snapshot may decide them; past the offline grace (or with no snapshot) every
     * field falls back to the supplied local state. A rejected session trusts nothing
     * local AT ALL, so its display matches enforcement (no Pro, no ad-free, no sharing):
     * tier/effective tier are FREE and the payment status is CANCELLED, while the roster
     * and seat count (not entitlements) keep showing the local values.
     */
    data class DashboardSnapshotFields(
        val tier: SubscriptionTier,
        val effectiveTier: SubscriptionTier,
        val paymentStatus: PaymentStatus,
        val team: List<TeamMember>,
        val seats: Int,
        val authoritative: Boolean
    )

    /**
     * Dashboard display decision for the snapshot-driven fields (tier, effective tier,
     * payment status, team roster, seats). Uses the same bounded grace as the policy
     * helpers ([cachedAuthoritativeSnapshot]) so Dashboard and quota/ad-free helpers never
     * disagree about whether the cached snapshot is still authoritative.
     */
    fun dashboardSnapshotFields(
        serverConfigured: Boolean,
        snapshot: AuthorizationSnapshot?,
        sessionRejected: Boolean,
        localTier: SubscriptionTier,
        localEffectiveTier: SubscriptionTier,
        localPaymentStatus: PaymentStatus,
        localTeam: List<TeamMember>,
        localSeats: Int,
        nowEpochSeconds: Long = currentEpochSeconds()
    ): DashboardSnapshotFields {
        if (serverConfigured && sessionRejected) {
            // Nothing local is trusted: display must match enforcement (isProEntitlement,
            // allowsSharingEntitlement and resolveEffectiveAdFree all grant nothing).
            return DashboardSnapshotFields(
                tier = SubscriptionTier.FREE,
                effectiveTier = SubscriptionTier.FREE,
                paymentStatus = PaymentStatus.CANCELLED,
                team = localTeam,
                seats = localSeats,
                authoritative = false
            )
        }
        val authoritative = cachedAuthoritativeSnapshot(serverConfigured, snapshot, nowEpochSeconds)
        return if (authoritative != null) {
            DashboardSnapshotFields(
                tier = authoritative.tier,
                effectiveTier = authoritative.effectiveTier,
                paymentStatus = authoritative.paymentStatus,
                team = authoritative.team,
                seats = authoritative.seats,
                authoritative = true
            )
        } else {
            DashboardSnapshotFields(
                tier = localTier,
                effectiveTier = localEffectiveTier,
                paymentStatus = localPaymentStatus,
                team = localTeam,
                seats = localSeats,
                authoritative = false
            )
        }
    }

    /** Tier + payment status a paywall should display for the current authority. */
    data class PaywallTierStatus(
        val tier: SubscriptionTier,
        val effectiveTier: SubscriptionTier,
        val paymentStatus: PaymentStatus
    )

    /**
     * Paywall display values shared by screens that only hold the local billing flow:
     * the same snapshot/grace/rejection rule as [dashboardSnapshotFields] so a paywall
     * on Profile/Reports/Equipment screens cannot show "Standard Free" to a
     * snapshot-entitled user (or trust local flags after a rejected session).
     */
    fun paywallTierStatus(
        serverConfigured: Boolean,
        snapshot: AuthorizationSnapshot?,
        sessionRejected: Boolean,
        localTier: SubscriptionTier,
        localEffectiveTier: SubscriptionTier = localTier,
        localPaymentStatus: PaymentStatus,
        nowEpochSeconds: Long = currentEpochSeconds()
    ): PaywallTierStatus {
        val fields = dashboardSnapshotFields(
            serverConfigured = serverConfigured,
            snapshot = snapshot,
            sessionRejected = sessionRejected,
            localTier = localTier,
            localEffectiveTier = localEffectiveTier,
            localPaymentStatus = localPaymentStatus,
            localTeam = emptyList(),
            localSeats = 5,
            nowEpochSeconds = nowEpochSeconds
        )
        return PaywallTierStatus(fields.tier, fields.effectiveTier, fields.paymentStatus)
    }

    /** Pro tiers only: AD_FREE is a lifetime ad-removal license, never Pro quota. */
    fun isProTier(tier: SubscriptionTier): Boolean =
        tier == SubscriptionTier.INDIVIDUAL_PRO || tier == SubscriptionTier.ENTERPRISE

    /**
     * True while the account is (or is still billed as) an Enterprise organization. Used to keep
     * organization fleet permissions role-gated even during an Enterprise delinquency grace.
     */
    fun isEnterpriseOrganization(subscriptionTier: SubscriptionTier, effectiveTier: SubscriptionTier): Boolean =
        subscriptionTier == SubscriptionTier.ENTERPRISE || effectiveTier == SubscriptionTier.ENTERPRISE

    /**
     * Asset registration/edit permission. Personal tiers (Standard Free, Ad-Free, Individual Pro)
     * let every signed-in local user manage their own on-device assets — the default USER role is
     * the standard solo-inspector account. Enterprise organizations keep the role matrix
     * (Manager / Account Admin / Owner) so subordinate members cannot alter shared fleet assets.
     */
    fun canManageAssetsOnTier(
        role: UserRole,
        subscriptionTier: SubscriptionTier,
        effectiveTier: SubscriptionTier
    ): Boolean = role.canManageAssets || !isEnterpriseOrganization(subscriptionTier, effectiveTier)

    /** Decommission permission mirrors asset management; Enterprise organizations keep role gating. */
    fun canDeleteAssetsOnTier(
        role: UserRole,
        subscriptionTier: SubscriptionTier,
        effectiveTier: SubscriptionTier
    ): Boolean = role.canDeleteAssets || !isEnterpriseOrganization(subscriptionTier, effectiveTier)

    /**
     * Authoritative Pro entitlement for quota enforcement. The cached signed snapshot
     * decides whenever the server is configured and within its offline grace (matching the
     * dashboard's display so Dashboard and Inspection agree); past the grace, or with no
     * snapshot, the locally derived flag is the fallback. A rejected server session trusts
     * nothing local and grants no Pro.
     */
    fun isProEntitlement(
        serverConfigured: Boolean,
        snapshot: AuthorizationSnapshot?,
        localIsPro: Boolean,
        nowEpochSeconds: Long = currentEpochSeconds(),
        sessionRejected: Boolean = false
    ): Boolean {
        if (serverConfigured && sessionRejected) return false
        val authoritative = cachedAuthoritativeSnapshot(serverConfigured, snapshot, nowEpochSeconds)
        return if (authoritative != null) isProTier(authoritative.effectiveTier) else localIsPro
    }

    /** Authoritative cross-account sharing / webhook / Drive dispatch entitlement. */
    fun allowsSharingEntitlement(
        serverConfigured: Boolean,
        snapshot: AuthorizationSnapshot?,
        localAllowsSharing: Boolean,
        nowEpochSeconds: Long = currentEpochSeconds(),
        sessionRejected: Boolean = false
    ): Boolean {
        if (serverConfigured && sessionRejected) return false
        val authoritative = cachedAuthoritativeSnapshot(serverConfigured, snapshot, nowEpochSeconds)
        return if (authoritative != null) authoritative.effectiveTier.allowsSharing else localAllowsSharing
    }

    /**
     * Role for read-only screens: the cached signed snapshot wins whenever the server is
     * configured and within its offline grace; past the grace the locally authenticated
     * user's role decides, defaulting to USER. A rejected server session is USER until a
     * new snapshot is stored.
     */
    fun resolveReadOnlyRole(
        serverConfigured: Boolean,
        snapshot: AuthorizationSnapshot?,
        localRole: UserRole?,
        nowEpochSeconds: Long = currentEpochSeconds(),
        sessionRejected: Boolean = false,
        authEmail: String? = null,
        authProvider: AuthProvider? = null,
        testControlsEnabled: Boolean = false
    ): UserRole {
        if (serverConfigured && sessionRejected) return UserRole.USER
        val authoritative = cachedAuthoritativeSnapshot(serverConfigured, snapshot, nowEpochSeconds)
        if (authoritative != null) return authoritative.role
        // Callers that pass the signed-in identity follow the same rules as the Dashboard /
        // Auth authority resolver (verified owner default, fail closed otherwise in release).
        if (authEmail != null || authProvider != null) {
            return resolveAuthoritativeRole(
                testControlsEnabled = testControlsEnabled,
                serverConfigured = serverConfigured,
                sessionRejected = false,
                authoritativeSnapshotRole = null,
                authEmail = authEmail,
                authProvider = authProvider,
                localRole = localRole ?: UserRole.USER
            )
        }
        return localRole ?: UserRole.USER
    }

    /**
     * Ad-free banner gating: a signed snapshot for the configured server can GRANT ad-free
     * (a server-provisioned paid tier hides ads before any local Play purchase is recorded),
     * and it keeps granting it while offline within [OFFLINE_GRACE_SECONDS] of its expiry.
     * It never hides a local paid grant, so the result is the OR of the authoritative
     * snapshot's effective tier and the local billing flag.
     *
     * Two distinct fallbacks that must not be conflated:
     *  - past the grace, or with no snapshot at all: the snapshot is stale/absent, so the
     *    local billing flag decides alone;
     *  - a server-rejected session: nothing local is trusted, so the result is false even
     *    when the local billing flag is set.
     */
    fun resolveEffectiveAdFree(
        serverConfigured: Boolean,
        snapshot: AuthorizationSnapshot?,
        localAdFree: Boolean,
        nowEpochSeconds: Long = currentEpochSeconds(),
        sessionRejected: Boolean = false
    ): Boolean {
        if (serverConfigured && sessionRejected) return false
        val snapshotAdFree =
            cachedAuthoritativeSnapshot(serverConfigured, snapshot, nowEpochSeconds)?.effectiveTier?.isAdFree ?: false
        return snapshotAdFree || localAdFree
    }
}
