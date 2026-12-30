package com.safetylog.app.ui.settings

import com.safetylog.app.data.auth.KeystoreDiagnostics
import org.junit.Assert.assertEquals
import org.junit.Test

class KeystoreVaultChipTest {

    private fun diag(functional: Boolean) = KeystoreDiagnostics(
        isFunctional = functional,
        securityLevel = "Software",
        cipherEngine = "AES/GCM/NoPadding",
        masterKeyAlias = "master",
        directCipherAlias = "cipher",
        roundTripVerified = functional,
        sha256Verified = functional,
        isHardwareBacked = false,
        latencyMs = 3L,
        errorMessage = if (functional) null else "self-test failed"
    )

    @Test
    fun chipStateMapsSelfTestResultTruthfully() {
        assertEquals(KeystoreVaultChip.UNTESTED, keystoreVaultChip(null))
        assertEquals(KeystoreVaultChip.ACTIVE, keystoreVaultChip(diag(true)))
        assertEquals(KeystoreVaultChip.FAILED, keystoreVaultChip(diag(false)))
    }

    @Test
    fun thrownSelfTestMapsToFailedNotUntested() {
        assertEquals(
            KeystoreVaultChip.FAILED,
            keystoreVaultChipFromResult { throw IllegalStateException("keystore unavailable") }
        )
        assertEquals(
            KeystoreVaultChip.ACTIVE,
            keystoreVaultChipFromResult { diag(true) }
        )
        assertEquals(
            KeystoreVaultChip.UNTESTED,
            keystoreVaultChipFromResult { null }
        )
    }

    @Test
    fun chipLabelsAreShortAndAccurate() {
        assertEquals("TESTING…", keystoreChipLabel(null))
        assertEquals("ACTIVE", keystoreChipLabel(KeystoreVaultChip.ACTIVE))
        assertEquals("FAILED", keystoreChipLabel(KeystoreVaultChip.FAILED))
        assertEquals("NOT TESTED", keystoreChipLabel(KeystoreVaultChip.UNTESTED))
    }
}
