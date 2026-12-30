package com.safetylog.app.ui.auth

import com.safetylog.app.data.auth.AuthorizationSnapshot
import com.safetylog.app.data.auth.PaymentStatus
import com.safetylog.app.data.auth.SubscriptionTier
import com.safetylog.app.data.auth.UserRole
import org.junit.Assert.assertEquals
import org.junit.Test

class AuthBillingGateRoleTest {

    private fun snapshot(role: UserRole, expiresAt: Long) = AuthorizationSnapshot(
        token = "token",
        email = "admin@example.com",
        role = role,
        tier = SubscriptionTier.ENTERPRISE,
        effectiveTier = SubscriptionTier.ENTERPRISE,
        paymentStatus = PaymentStatus.ACTIVE,
        seats = 5,
        team = emptyList(),
        expiresAtEpochSeconds = expiresAt,
        issuedAtEpochSeconds = expiresAt - 900
    )

    @Test
    fun releaseServerConfiguredWithoutAuthoritativeSnapshotFallsBackToUser() {
        val now = 1_800_000_000L
        assertEquals(
            UserRole.USER,
            resolveBillingGateRole(
                serverConfigured = true,
                snapshot = null,
                localRole = UserRole.ACCOUNT_ADMIN,
                sessionRejected = false,
                testControlsEnabled = false,
                nowEpochSeconds = now
            )
        )
        // Expired beyond the offline grace: same fail-closed release behavior.
        assertEquals(
            UserRole.USER,
            resolveBillingGateRole(
                serverConfigured = true,
                snapshot = snapshot(UserRole.ACCOUNT_ADMIN, expiresAt = now - 3 * 86_400L),
                localRole = UserRole.ACCOUNT_ADMIN,
                sessionRejected = false,
                testControlsEnabled = false,
                nowEpochSeconds = now
            )
        )
    }

    @Test
    fun releaseVerifiedOwnerKeepsOwnerWithoutAuthoritativeSnapshot() {
        val now = 1_800_000_000L
        assertEquals(
            UserRole.OWNER,
            resolveBillingGateRole(
                serverConfigured = true,
                snapshot = null,
                localRole = UserRole.USER,
                sessionRejected = false,
                testControlsEnabled = false,
                nowEpochSeconds = now,
                verifiedOwner = true
            )
        )
        // Rejected server session still locks everything, owner included.
        assertEquals(
            UserRole.USER,
            resolveBillingGateRole(
                serverConfigured = true,
                snapshot = null,
                localRole = UserRole.OWNER,
                sessionRejected = true,
                testControlsEnabled = false,
                nowEpochSeconds = now,
                verifiedOwner = true
            )
        )
        // An authoritative snapshot role still wins.
        assertEquals(
            UserRole.MANAGER,
            resolveBillingGateRole(
                serverConfigured = true,
                snapshot = snapshot(UserRole.MANAGER, expiresAt = now + 300L),
                localRole = UserRole.OWNER,
                sessionRejected = false,
                testControlsEnabled = false,
                nowEpochSeconds = now,
                verifiedOwner = true
            )
        )
    }

    @Test
    fun testControlsKeepLocalRoleFallbackWhenNoSnapshotIsAuthoritative() {
        val now = 1_800_000_000L
        assertEquals(
            UserRole.MANAGER,
            resolveBillingGateRole(
                serverConfigured = true,
                snapshot = null,
                localRole = UserRole.MANAGER,
                sessionRejected = false,
                testControlsEnabled = true,
                nowEpochSeconds = now
            )
        )
    }

    @Test
    fun authoritativeSnapshotRoleWinsAndRejectedSessionIsUser() {
        val now = 1_800_000_000L
        val valid = snapshot(UserRole.ACCOUNT_ADMIN, expiresAt = now + 300L)
        assertEquals(
            UserRole.ACCOUNT_ADMIN,
            resolveBillingGateRole(
                serverConfigured = true,
                snapshot = valid,
                localRole = UserRole.USER,
                sessionRejected = false,
                testControlsEnabled = false,
                nowEpochSeconds = now
            )
        )
        assertEquals(
            UserRole.USER,
            resolveBillingGateRole(
                serverConfigured = true,
                snapshot = valid,
                localRole = UserRole.ACCOUNT_ADMIN,
                sessionRejected = true,
                testControlsEnabled = false,
                nowEpochSeconds = now
            )
        )
        // Non-server release build fails closed to USER (same as the other role resolvers).
        assertEquals(
            UserRole.USER,
            resolveBillingGateRole(
                serverConfigured = false,
                snapshot = null,
                localRole = UserRole.MANAGER,
                sessionRejected = false,
                testControlsEnabled = false,
                nowEpochSeconds = now
            )
        )
        // Test builds keep the local fallback.
        assertEquals(
            UserRole.MANAGER,
            resolveBillingGateRole(
                serverConfigured = false,
                snapshot = null,
                localRole = UserRole.MANAGER,
                sessionRejected = false,
                testControlsEnabled = true,
                nowEpochSeconds = now
            )
        )
    }
}
