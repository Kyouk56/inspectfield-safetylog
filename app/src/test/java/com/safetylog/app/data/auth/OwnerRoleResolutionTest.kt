package com.safetylog.app.data.auth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OwnerRoleResolutionTest {

    @Test
    fun onlyVerifiedProviderAllowlistedEmailsAreVerifiedOwners() {
        assertTrue(AuthorizationConfig.isVerifiedOwner("jdesrosiers88@gmail.com", AuthProvider.GOOGLE, true))
        assertTrue(AuthorizationConfig.isVerifiedOwner("  HexEngineLabs@gmail.com ", AuthProvider.GOOGLE, true))
        // Verified-owner fallback requires a server-configured build (shipped release); a
        // non-server build fails closed for every provider, including sandbox Google fallback.
        assertFalse(AuthorizationConfig.isVerifiedOwner("jdesrosiers88@gmail.com", AuthProvider.GOOGLE, false))
        // Server-credential email sign-in qualifies only when the server is configured.
        assertTrue(AuthorizationConfig.isVerifiedOwner("jdesrosiers88@gmail.com", AuthProvider.EMAIL, true))
        assertFalse(AuthorizationConfig.isVerifiedOwner("jdesrosiers88@gmail.com", AuthProvider.EMAIL, false))
        assertFalse(AuthorizationConfig.isVerifiedOwner("jdesrosiers88@gmail.com", AuthProvider.MICROSOFT, true))
        assertFalse(AuthorizationConfig.isVerifiedOwner("jdesrosiers88@gmail.com", AuthProvider.CORPORATE_SSO, true))
        assertFalse(AuthorizationConfig.isVerifiedOwner("jdesrosiers88@gmail.com", AuthProvider.ENTERPRISE_SSO, true))
        assertFalse(AuthorizationConfig.isVerifiedOwner("jdesrosiers88@gmail.com", null, true))
        assertFalse(AuthorizationConfig.isVerifiedOwner("someone@example.com", AuthProvider.GOOGLE, true))
        assertFalse(AuthorizationConfig.isVerifiedOwner("someone@example.com", AuthProvider.EMAIL, true))
        assertFalse(AuthorizationConfig.isVerifiedOwner(null, AuthProvider.GOOGLE, true))
        assertFalse(AuthorizationConfig.isVerifiedOwner("", AuthProvider.GOOGLE, true))
    }

    @Test
    fun releaseDefaultsVerifiedGoogleOwnerToOwnerWithoutAuthoritativeSnapshot() {
        assertEquals(
            UserRole.OWNER,
            AuthorizationPolicy.resolveAuthoritativeRole(
                testControlsEnabled = false,
                serverConfigured = true,
                sessionRejected = false,
                authoritativeSnapshotRole = null,
                authEmail = "jdesrosiers88@gmail.com",
                authProvider = AuthProvider.GOOGLE,
                localRole = UserRole.USER
            )
        )
        // Non-server release build fails closed: no verified-owner fallback without server config.
        assertEquals(
            UserRole.USER,
            AuthorizationPolicy.resolveAuthoritativeRole(
                testControlsEnabled = false,
                serverConfigured = false,
                sessionRejected = false,
                authoritativeSnapshotRole = null,
                authEmail = "hexenginelabs@gmail.com",
                authProvider = AuthProvider.GOOGLE,
                localRole = UserRole.OWNER
            )
        )
    }

    @Test
    fun releaseOwnerEmailViaVerifiedProvidersDefaultsToOwnerAndOthersNeedSnapshot() {
        // Legacy persisted email-credential owner session (pre-server-authority) keeps OWNER.
        assertEquals(
            UserRole.OWNER,
            AuthorizationPolicy.resolveAuthoritativeRole(
                testControlsEnabled = false,
                serverConfigured = true,
                sessionRejected = false,
                authoritativeSnapshotRole = null,
                authEmail = "jdesrosiers88@gmail.com",
                authProvider = AuthProvider.EMAIL,
                localRole = UserRole.OWNER
            )
        )
        // A self-declared email owner in a non-server release build never elevates.
        assertEquals(
            UserRole.USER,
            AuthorizationPolicy.resolveAuthoritativeRole(
                testControlsEnabled = false,
                serverConfigured = false,
                sessionRejected = false,
                authoritativeSnapshotRole = null,
                authEmail = "jdesrosiers88@gmail.com",
                authProvider = AuthProvider.EMAIL,
                localRole = UserRole.OWNER
            )
        )
        // Self-declared sandbox/demo providers never elevate in release.
        assertEquals(
            UserRole.USER,
            AuthorizationPolicy.resolveAuthoritativeRole(
                testControlsEnabled = false,
                serverConfigured = true,
                sessionRejected = false,
                authoritativeSnapshotRole = null,
                authEmail = "jdesrosiers88@gmail.com",
                authProvider = AuthProvider.MICROSOFT,
                localRole = UserRole.OWNER
            )
        )
        // Non-owner accounts need a signed snapshot in a server-configured release build.
        assertEquals(
            UserRole.USER,
            AuthorizationPolicy.resolveAuthoritativeRole(
                testControlsEnabled = false,
                serverConfigured = true,
                sessionRejected = false,
                authoritativeSnapshotRole = null,
                authEmail = "someone@example.com",
                authProvider = AuthProvider.EMAIL,
                localRole = UserRole.MANAGER
            )
        )
        assertEquals(
            UserRole.USER,
            AuthorizationPolicy.resolveAuthoritativeRole(
                testControlsEnabled = false,
                serverConfigured = true,
                sessionRejected = false,
                authoritativeSnapshotRole = null,
                authEmail = null,
                authProvider = null,
                localRole = UserRole.OWNER
            )
        )
    }

    @Test
    fun authoritativeSnapshotAlwaysWinsOverOwnerFallback() {
        assertEquals(
            UserRole.ACCOUNT_ADMIN,
            AuthorizationPolicy.resolveAuthoritativeRole(
                testControlsEnabled = false,
                serverConfigured = true,
                sessionRejected = false,
                authoritativeSnapshotRole = UserRole.ACCOUNT_ADMIN,
                authEmail = "jdesrosiers88@gmail.com",
                authProvider = AuthProvider.GOOGLE,
                localRole = UserRole.OWNER
            )
        )
        // A rejected server session trusts nothing local, even a verified owner.
        assertEquals(
            UserRole.USER,
            AuthorizationPolicy.resolveAuthoritativeRole(
                testControlsEnabled = false,
                serverConfigured = true,
                sessionRejected = true,
                authoritativeSnapshotRole = null,
                authEmail = "jdesrosiers88@gmail.com",
                authProvider = AuthProvider.GOOGLE,
                localRole = UserRole.OWNER
            )
        )
    }

    @Test
    fun testControlsKeepLocalRoleFallbackAndSanitizeOwner() {
        assertEquals(
            UserRole.MANAGER,
            AuthorizationPolicy.resolveAuthoritativeRole(
                testControlsEnabled = true,
                serverConfigured = true,
                sessionRejected = false,
                authoritativeSnapshotRole = null,
                authEmail = "someone@example.com",
                authProvider = AuthProvider.EMAIL,
                localRole = UserRole.MANAGER
            )
        )
        assertEquals(
            UserRole.OWNER,
            AuthorizationPolicy.resolveAuthoritativeRole(
                testControlsEnabled = true,
                serverConfigured = true,
                sessionRejected = false,
                authoritativeSnapshotRole = null,
                authEmail = "jdesrosiers88@gmail.com",
                authProvider = AuthProvider.EMAIL,
                localRole = UserRole.OWNER
            )
        )
        assertEquals(
            UserRole.USER,
            AuthorizationPolicy.resolveAuthoritativeRole(
                testControlsEnabled = true,
                serverConfigured = true,
                sessionRejected = false,
                authoritativeSnapshotRole = null,
                authEmail = "someone@example.com",
                authProvider = AuthProvider.GOOGLE,
                localRole = UserRole.OWNER
            )
        )
    }

    @Test
    fun releaseRolePreviewOnlyLowersPrivilegeAndNeverEscalates() {
        // Owner can preview any lower role and restore Owner via null.
        assertEquals(UserRole.OWNER, AuthorizationPolicy.resolvePreviewRole(UserRole.OWNER, null))
        assertEquals(UserRole.ACCOUNT_ADMIN, AuthorizationPolicy.resolvePreviewRole(UserRole.OWNER, UserRole.ACCOUNT_ADMIN))
        assertEquals(UserRole.MANAGER, AuthorizationPolicy.resolvePreviewRole(UserRole.OWNER, UserRole.MANAGER))
        assertEquals(UserRole.USER, AuthorizationPolicy.resolvePreviewRole(UserRole.OWNER, UserRole.USER))
        // Manager can preview User but never escalate to Admin/Owner.
        assertEquals(UserRole.USER, AuthorizationPolicy.resolvePreviewRole(UserRole.MANAGER, UserRole.USER))
        assertEquals(UserRole.MANAGER, AuthorizationPolicy.resolvePreviewRole(UserRole.MANAGER, UserRole.ACCOUNT_ADMIN))
        assertEquals(UserRole.MANAGER, AuthorizationPolicy.resolvePreviewRole(UserRole.MANAGER, UserRole.OWNER))
        // A USER-level authoritative role cannot preview anyone upward.
        assertEquals(UserRole.USER, AuthorizationPolicy.resolvePreviewRole(UserRole.USER, UserRole.OWNER))
        assertEquals(UserRole.USER, AuthorizationPolicy.resolvePreviewRole(UserRole.USER, UserRole.MANAGER))
    }

    @Test
    fun readOnlyScreenRoleFollowsVerifiedOwnerDefaultAndFailsClosedForOthers() {
        // Signed-in identity passed (release screens): verified owner defaults OWNER; other
        // accounts without a snapshot fail closed to USER instead of trusting stale local role.
        assertEquals(
            UserRole.OWNER,
            AuthorizationPolicy.resolveReadOnlyRole(
                serverConfigured = true,
                snapshot = null,
                localRole = UserRole.USER,
                authEmail = "jdesrosiers88@gmail.com",
                authProvider = AuthProvider.GOOGLE,
                testControlsEnabled = false
            )
        )
        assertEquals(
            UserRole.USER,
            AuthorizationPolicy.resolveReadOnlyRole(
                serverConfigured = true,
                snapshot = null,
                localRole = UserRole.MANAGER,
                authEmail = "someone@example.com",
                authProvider = AuthProvider.EMAIL,
                testControlsEnabled = false
            )
        )
        // Non-server release build fails closed to USER (no local/roster-derived roles).
        assertEquals(
            UserRole.USER,
            AuthorizationPolicy.resolveReadOnlyRole(
                serverConfigured = false,
                snapshot = null,
                localRole = UserRole.MANAGER,
                authEmail = "someone@example.com",
                authProvider = AuthProvider.EMAIL,
                testControlsEnabled = false
            )
        )
        // Test builds keep the local/selected role.
        assertEquals(
            UserRole.ACCOUNT_ADMIN,
            AuthorizationPolicy.resolveReadOnlyRole(
                serverConfigured = true,
                snapshot = null,
                localRole = UserRole.ACCOUNT_ADMIN,
                authEmail = "someone@example.com",
                authProvider = AuthProvider.EMAIL,
                testControlsEnabled = true
            )
        )
    }

    @Test
    fun sessionRejectedAlwaysFailsClosedEvenForVerifiedOwnerFallback() {
        assertFalse(
            AuthorizationPolicy.privilegedActionAllowed(
                serverConfigured = true,
                hasSignedSnapshot = true,
                snapshotExpired = false,
                online = true,
                localFallbackAllowed = false,
                verifiedOwnerFallback = true,
                sessionRejected = true
            )
        )
        assertFalse(
            AuthorizationPolicy.privilegedActionAllowed(
                serverConfigured = true,
                hasSignedSnapshot = true,
                snapshotExpired = false,
                online = true,
                localFallbackAllowed = false,
                sessionRejected = true
            )
        )
        assertTrue(
            AuthorizationPolicy.privilegedActionAllowed(
                serverConfigured = true,
                hasSignedSnapshot = true,
                snapshotExpired = false,
                online = true,
                localFallbackAllowed = false,
                sessionRejected = false
            )
        )
    }

    @Test
    fun verifiedOwnerFallbackUnblocksLocalEquipmentMutationsOnly() {
        // Strict gate stays fail-closed without a snapshot.
        assertFalse(AuthorizationPolicy.privilegedActionAllowed(true, false, true, true, false))
        // The equipment-only gate passes verifiedOwnerFallback to allow the owner through.
        assertTrue(
            AuthorizationPolicy.privilegedActionAllowed(
                serverConfigured = true,
                hasSignedSnapshot = false,
                snapshotExpired = true,
                online = true,
                localFallbackAllowed = false,
                verifiedOwnerFallback = true
            )
        )
        assertFalse(
            AuthorizationPolicy.privilegedActionAllowed(
                serverConfigured = true,
                hasSignedSnapshot = false,
                snapshotExpired = true,
                online = true,
                localFallbackAllowed = false,
                verifiedOwnerFallback = false
            )
        )
        // The verified-owner fallback never applies in a non-server build.
        assertFalse(
            AuthorizationPolicy.privilegedActionAllowed(
                serverConfigured = false,
                hasSignedSnapshot = false,
                snapshotExpired = true,
                online = true,
                localFallbackAllowed = false,
                verifiedOwnerFallback = true
            )
        )
    }
}
