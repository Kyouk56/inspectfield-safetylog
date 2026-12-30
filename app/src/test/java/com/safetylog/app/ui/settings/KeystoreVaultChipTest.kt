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
}
