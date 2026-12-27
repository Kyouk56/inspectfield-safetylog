package com.safetylog.app.data.auth

/**
 * Pure policy for privileged actions. Kept free of Android/BuildConfig dependencies so
 * the fail-closed rule can be unit tested directly.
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
     * The signed snapshot that may drive an *enforced* entitlement decision: it must be
     * configured, present and unexpired. Read-only UI may render from an expired cached
     * snapshot, but quota/sharing enforcement never uses one.
     */
    fun unexpiredAuthoritativeSnapshot(
        serverConfigured: Boolean,
        snapshot: AuthorizationSnapshot?
    ): AuthorizationSnapshot? = snapshot?.takeIf { serverConfigured && !it.isExpired }

    /** Pro tiers only: AD_FREE is a lifetime ad-removal license, never Pro quota. */
    fun isProTier(tier: SubscriptionTier): Boolean =
        tier == SubscriptionTier.INDIVIDUAL_PRO || tier == SubscriptionTier.ENTERPRISE

    /**
     * Authoritative Pro entitlement for quota enforcement. Falls back to the locally
     * derived flag only when no unexpired signed snapshot is available.
     */
    fun isProEntitlement(
        serverConfigured: Boolean,
        snapshot: AuthorizationSnapshot?,
        localIsPro: Boolean
    ): Boolean {
        val authoritative = unexpiredAuthoritativeSnapshot(serverConfigured, snapshot)
        return if (authoritative != null) isProTier(authoritative.effectiveTier) else localIsPro
    }

    /** Authoritative cross-account sharing / webhook / Drive dispatch entitlement. */
    fun allowsSharingEntitlement(
        serverConfigured: Boolean,
        snapshot: AuthorizationSnapshot?,
        localAllowsSharing: Boolean
    ): Boolean {
        val authoritative = unexpiredAuthoritativeSnapshot(serverConfigured, snapshot)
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
     * Ad-free banner gating: an unexpired signed snapshot can GRANT ad-free (a
     * server-provisioned paid tier hides ads before any local Play purchase is recorded),
     * but it never hides a local paid grant, and a stale/expired snapshot is ignored —
     * the local billing flag is the fallback whenever no unexpired snapshot is available.
     */
    fun resolveEffectiveAdFree(
        serverConfigured: Boolean,
        snapshot: AuthorizationSnapshot?,
        localAdFree: Boolean
    ): Boolean {
        val snapshotAdFree =
            unexpiredAuthoritativeSnapshot(serverConfigured, snapshot)?.effectiveTier?.isAdFree ?: false
        return snapshotAdFree || localAdFree
    }
}
