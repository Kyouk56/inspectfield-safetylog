package com.safetylog.app.data.auth

import com.safetylog.app.data.auth.AuthRepository.Companion.resolveGoogleSignInMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure-policy coverage for auth routing, account-switch detection and first-run profile. */
class AuthRepositoryPolicyTest {

    // --- D: Google sign-in must not fail open when a server is configured ---

    @Test
    fun googleSignInFailsClosedWithoutClientIdWhenServerIsConfigured() {
        assertEquals(
            AuthRepository.GoogleSignInMode.UNAVAILABLE,
            resolveGoogleSignInMode(sandboxMode = false, effectiveClientId = null, serverConfigured = true)
        )
        assertEquals(
            AuthRepository.GoogleSignInMode.UNAVAILABLE,
            resolveGoogleSignInMode(sandboxMode = false, effectiveClientId = "   ", serverConfigured = true)
        )
        assertEquals(
            AuthRepository.GoogleSignInMode.LIVE,
            resolveGoogleSignInMode(sandboxMode = false, effectiveClientId = "client-id", serverConfigured = true)
        )
        assertEquals(
            AuthRepository.GoogleSignInMode.LIVE,
            resolveGoogleSignInMode(sandboxMode = false, effectiveClientId = "client-id", serverConfigured = false)
        )
    }

    @Test
    fun googleSignInLocalFallbackOnlyWithoutServerOrInSandboxMode() {
        assertEquals(
            "non-server builds with no client id keep the local fallback",
            AuthRepository.GoogleSignInMode.SANDBOX_FALLBACK,
            resolveGoogleSignInMode(sandboxMode = false, effectiveClientId = null, serverConfigured = false)
        )
        assertEquals(
            "explicit sandbox mode still falls back to the local session",
            AuthRepository.GoogleSignInMode.SANDBOX_FALLBACK,
            resolveGoogleSignInMode(sandboxMode = true, effectiveClientId = null, serverConfigured = true)
        )
    }

    // --- C: account-switch detection that triggers the billing reset ---

    @Test
    fun accountSwitchResetTriggersOnlyWhenADifferentSignedInAccountIsReplaced() {
        assertTrue(AuthRepository.shouldResetAccountState("owner@example.com", "other@example.com"))
        assertTrue(AuthRepository.shouldResetAccountState("Owner@Example.com", "other@example.com"))
        assertFalse(AuthRepository.shouldResetAccountState("owner@example.com", "owner@example.com"))
        assertFalse(AuthRepository.shouldResetAccountState(" owner@example.com ", "OWNER@EXAMPLE.COM"))
        assertFalse(
            "signed-out state has no previous account to wipe",
            AuthRepository.shouldResetAccountState(null, "other@example.com")
        )
        assertFalse(AuthRepository.shouldResetAccountState("", "other@example.com"))
        assertTrue(
            "a different account replacing a stale stored email resets",
            AuthRepository.shouldResetAccountState("stale@example.com", "new@example.com")
        )
    }

    // --- K: first-run profile makes no certification claim ---

    @Test
    fun defaultInspectorProfileHasBlankCertificationNumber() {
        val profile = AuthRepository.defaultInspectorProfile(
            AuthUser(
                userId = "auth_1",
                email = "inspector@example.com",
                displayName = "Field Inspector"
            )
        )
        assertEquals(1, profile.id)
        assertEquals("InspectField Safety Services", profile.companyName)
        assertEquals("Field Inspector", profile.inspectorName)
        assertEquals("inspector@example.com", profile.contactEmail)
        assertEquals("a fresh profile must not stamp an unearned certification", "", profile.certificationNumber)
        assertFalse(profile.certificationNumber.contains("OSHA", ignoreCase = true))
        assertFalse(profile.certificationNumber.contains("NFPA", ignoreCase = true))
    }

    @Test
    fun defaultInspectorProfileFallsBackForBlankIdentity() {
        val profile = AuthRepository.defaultInspectorProfile(
            AuthUser(userId = "auth_2", email = "  ", displayName = "  ")
        )
        assertEquals("Safety Inspector", profile.inspectorName)
        assertEquals("", profile.contactEmail)
        assertEquals("", profile.certificationNumber)
    }
}
