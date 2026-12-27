package com.safetylog.app.data.auth

/**
 * Pure policy for privileged actions and entitlements. Kept free of Android/BuildConfig
 * dependencies so the rules can be unit tested directly.
 *
 * Cached-signed-snapshot rule shared by every screen:
 *  - a signed snapshot is the last decision the server issued for this account, so it
 *    drives read-only role and entitlement display/enforcement even after it expires
 *    (offline paid users keep their server-issued entitlement);
 *  - it can grant ad-free / Pro, but it never hides a local paid grant;
 *  - only privileged mutations additionally require an unexpired snapshot plus
 *    connectivity ([privilegedActionAllowed]).
 */
object AuthorizationPolicy {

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
     * The signed snapshot that may drive an entitlement decision: present and issued by the
     * configured server. Expiry is deliberately ignored — an expired snapshot is still the
     * last decision the server signed, and dropping it offline would strip a paying
     * subscriber's server-issued entitlement while the auto-refresh loop is catching up.
     * Privileged mutations still require an unexpired snapshot and connectivity.
     */
    fun cachedAuthoritativeSnapshot(
        serverConfigured: Boolean,
        snapshot: AuthorizationSnapshot?
    ): AuthorizationSnapshot? = snapshot?.takeIf { serverConfigured }

    /** Pro tiers only: AD_FREE is a lifetime ad-removal license, never Pro quota. */
    fun isProTier(tier: SubscriptionTier): Boolean =
        tier == SubscriptionTier.INDIVIDUAL_PRO || tier == SubscriptionTier.ENTERPRISE

    /**
     * Authoritative Pro entitlement for quota enforcement. The cached signed snapshot
     * decides whenever the server is configured (expired snapshots included, matching the
     * dashboard's display so Dashboard and Inspection agree); the locally derived flag is
     * only a fallback when no snapshot is available.
     */
    fun isProEntitlement(
        serverConfigured: Boolean,
        snapshot: AuthorizationSnapshot?,
        localIsPro: Boolean
    ): Boolean {
        val authoritative = cachedAuthoritativeSnapshot(serverConfigured, snapshot)
        return if (authoritative != null) isProTier(authoritative.effectiveTier) else localIsPro
    }

    /** Authoritative cross-account sharing / webhook / Drive dispatch entitlement. */
    fun allowsSharingEntitlement(
        serverConfigured: Boolean,
        snapshot: AuthorizationSnapshot?,
        localAllowsSharing: Boolean
    ): Boolean {
        val authoritative = cachedAuthoritativeSnapshot(serverConfigured, snapshot)
        return if (authoritative != null) authoritative.effectiveTier.allowsSharing else localAllowsSharing
    }

    /**
     * Role for read-only screens: the cached signed snapshot wins whenever the server is
     * configured (including expired snapshots, matching the dashboard's read-only rule);
     * otherwise the locally authenticated user's role, defaulting to USER.
     */
    fun resolveReadOnlyRole(
        serverConfigured: Boolean,
        snapshot: AuthorizationSnapshot?,
        localRole: UserRole?
    ): UserRole = if (serverConfigured && snapshot != null) snapshot.role else localRole ?: UserRole.USER

    /**
     * Ad-free banner gating: a signed snapshot for the configured server can GRANT ad-free
     * (a server-provisioned paid tier hides ads before any local Play purchase is recorded),
     * and it keeps granting it after the TTL expires while offline. It never hides a local
     * paid grant, so the result is the OR of the snapshot's effective tier and the local
     * billing flag. With no snapshot (or no server) the local flag decides alone.
     */
    fun resolveEffectiveAdFree(
        serverConfigured: Boolean,
        snapshot: AuthorizationSnapshot?,
        localAdFree: Boolean
    ): Boolean {
        val snapshotAdFree =
            cachedAuthoritativeSnapshot(serverConfigured, snapshot)?.effectiveTier?.isAdFree ?: false
        return snapshotAdFree || localAdFree
    }
}
