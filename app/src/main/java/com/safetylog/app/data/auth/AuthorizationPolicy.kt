package com.safetylog.app.data.auth

/**
 * Pure policy for privileged actions and entitlements. Kept free of Android/BuildConfig
 * dependencies so the rules can be unit tested directly.
 *
 * Cached-signed-snapshot rule shared by every screen:
 *  - a signed snapshot is the last decision the server issued for this account, so it
 *    drives read-only role and entitlement display/enforcement even after it expires —
 *    but the offline grace is bounded: a snapshot is only authoritative until
 *    [OFFLINE_GRACE_SECONDS] after its own expiry, after which the local rule decides
 *    again instead of honouring an indefinitely stale server decision;
 *  - while authoritative it can grant ad-free / Pro, but it never hides a local paid grant;
 *  - when the server rejected the session (repeated 401s on auto-refresh) nothing local is
 *    trusted: Pro/sharing/ad-free are false and the role is USER until a successful
 *    sign-in stores a new snapshot;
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

    /** Epoch seconds; overridable in helpers so the grace boundary is testable. */
    fun currentEpochSeconds(): Long = System.currentTimeMillis() / 1000L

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
        localFallbackAllowed: Boolean
    ): Boolean {
        if (localFallbackAllowed) return true
        if (!serverConfigured) return false
        if (!online) return false
        if (!hasSignedSnapshot) return false
        return !snapshotExpired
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

    /** Pro tiers only: AD_FREE is a lifetime ad-removal license, never Pro quota. */
    fun isProTier(tier: SubscriptionTier): Boolean =
        tier == SubscriptionTier.INDIVIDUAL_PRO || tier == SubscriptionTier.ENTERPRISE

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
        sessionRejected: Boolean = false
    ): UserRole {
        if (serverConfigured && sessionRejected) return UserRole.USER
        val authoritative = cachedAuthoritativeSnapshot(serverConfigured, snapshot, nowEpochSeconds)
        return authoritative?.role ?: localRole ?: UserRole.USER
    }

    /**
     * Ad-free banner gating: a signed snapshot for the configured server can GRANT ad-free
     * (a server-provisioned paid tier hides ads before any local Play purchase is recorded),
     * and it keeps granting it while offline within [OFFLINE_GRACE_SECONDS] of its expiry.
     * It never hides a local paid grant, so the result is the OR of the authoritative
     * snapshot's effective tier and the local billing flag. Past the grace, with no
     * snapshot, or while the server session is rejected, the local flag decides alone
     * (a rejected session grants no ad-free at all).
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
