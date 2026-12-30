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
        assertEquals(
            UserRole.MANAGER,
            resolveBillingGateRole(
                serverConfigured = false,
                snapshot = null,
                localRole = UserRole.MANAGER,
                sessionRejected = false,
                testControlsEnabled = false,
                nowEpochSeconds = now
            )
        )
    }
}
