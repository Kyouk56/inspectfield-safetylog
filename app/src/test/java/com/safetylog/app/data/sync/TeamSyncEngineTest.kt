package com.safetylog.app.data.sync

import com.safetylog.app.data.auth.EncryptedPayload
import com.safetylog.app.data.model.EquipmentItem
import com.safetylog.app.data.model.InspectionRecord
import org.junit.Assert.*
import org.junit.Test

class TeamSyncEngineTest {

    @Test
    fun exportIncludesReminderSettingsAndStableInspectionIds() {
        val equipment = EquipmentItem(
            id = 7L,
            tagId = "FE-TEST-01",
            locationDescription = "Warehouse Zone A",
            equipmentType = "10lb ABC Dry Chemical",
            reminderEnabled = false,
            reminderLeadDays = 3
        )
        val inspection = InspectionRecord(
            syncId = "stable-sync-id-123",
            equipmentId = 7L,
            isPressureOk = true,
            isHoseIntact = true,
            isPinSealed = true,
            isSignagePresent = true,
            isAccessUnobstructed = true,
            overallStatus = "PASSED",
            signaturePath = "/local/signature.png"
        )
        val root = TeamSyncEngine.buildPackageJson(
            allEquipment = listOf(equipment),
            equipmentById = mapOf(7L to equipment),
            allInspections = listOf(inspection),
            organizationId = "CORP-SAFETY-99",
            cryptoMode = "passphrase"
        )

        assertEquals(PackageCrypto.ENVELOPE_VERSION, root.getInt("version"))
        assertEquals("passphrase", root.getString("cryptoMode"))
        assertEquals("CORP-SAFETY-99", root.getString("organizationId"))

        val eq = root.getJSONArray("equipment").getJSONObject(0)
        assertEquals("FE-TEST-01", eq.getString("tagId"))
        assertFalse(eq.getBoolean("reminderEnabled"))
        assertEquals(3, eq.getInt("reminderLeadDays"))

        val ins = root.getJSONArray("inspections").getJSONObject(0)
        assertEquals("stable-sync-id-123", ins.getString("syncId"))
        assertEquals("FE-TEST-01", ins.getString("equipmentTag"))
        assertEquals("PASSED", ins.getString("overallStatus"))
    }

    @Test
    fun testEncryptedPayloadSerializationRoundtrip() {
        val originalJson = "{\"version\":2,\"organizationId\":\"TEST_ORG\"}"
        val fakeIv = "aXYxMjM0NTY3ODkwMTI="
        val fakeCipher = "Y2lwaGVydGV4dERhdGExMjM0NTY3OA=="

        val payload = EncryptedPayload(ivBase64 = fakeIv, cipherTextBase64 = fakeCipher)
        val serialized = payload.toSerialized()

        val parsed = EncryptedPayload.fromSerialized(serialized)
        assertNotNull(parsed)
        assertEquals(fakeIv, parsed?.ivBase64)
        assertEquals(fakeCipher, parsed?.cipherTextBase64)
    }

    @Test
    fun testDefaultRestEndpoint() {
        assertEquals("https://api.safetylog.com/v1/sync", TeamSyncEngine.DEFAULT_REST_ENDPOINT)
        assertEquals(".safetylog.enc", TeamSyncEngine.SYNC_FILE_EXTENSION)
    }

    @Test
    fun importCountsOnlyNewNormalizedUniqueTags() {
        assertEquals(
            0,
            TeamSyncEngine.countNewImportTags(emptyList(), emptySet())
        )
        assertEquals(
            0,
            TeamSyncEngine.countNewImportTags(listOf(" ", "FE-1"), setOf("FE-1"))
        )
        // Case/duplicate collapsing: only one new asset.
        assertEquals(
            1,
            TeamSyncEngine.countNewImportTags(listOf("fe-2", " FE-2 ", "FE-1"), setOf("FE-1"))
        )
        assertEquals(
            2,
            TeamSyncEngine.countNewImportTags(listOf("FE-10", "FE-11", "FE-12"), setOf("fe-10"))
        )
    }

    @Test
    fun enterpriseEndpointsMustBeHttps() {
        assertTrue(TeamSyncEngine.isHttpsUrl("https://sync.example.com/v1"))
        assertTrue(TeamSyncEngine.isHttpsUrl("  HTTPS://sync.example.com/v1  "))
        assertFalse(TeamSyncEngine.isHttpsUrl("http://sync.example.com/v1"))
        assertFalse(TeamSyncEngine.isHttpsUrl("ftp://sync.example.com/v1"))
        assertFalse(TeamSyncEngine.isHttpsUrl("sync.example.com/v1"))
        assertFalse(TeamSyncEngine.isHttpsUrl(""))
    }

    @Test
    fun webhookTargetsCannotReachLoopbackPrivateOrUnspecifiedAddresses() {
        // IP literals only: no DNS required for these checks.
        assertFalse(TeamSyncEngine.isHttpsUrl("https://127.0.0.1/hook"))
        assertFalse(TeamSyncEngine.isHttpsUrl("https://localhost/hook"))
        assertFalse(TeamSyncEngine.isHttpsUrl("https://[::1]/hook"))
        assertFalse(TeamSyncEngine.isHttpsUrl("https://10.0.0.5/hook"))
        assertFalse(TeamSyncEngine.isHttpsUrl("https://172.16.0.1/hook"))
        assertFalse(TeamSyncEngine.isHttpsUrl("https://192.168.1.20/hook"))
        assertFalse(TeamSyncEngine.isHttpsUrl("https://169.254.169.254/latest/meta-data"))
        assertFalse(TeamSyncEngine.isHttpsUrl("https://0.0.0.0/hook"))
        assertFalse(TeamSyncEngine.isHttpsUrl("https://[::]/hook"))
        assertFalse(TeamSyncEngine.isHttpsUrl("https://printer.local/hook"))
        assertFalse(TeamSyncEngine.isHttpsUrl("https://metadata.google.internal/computeMetadata/v1"))

        assertTrue(TeamSyncEngine.isHttpsUrl("https://93.184.216.34/hook"))
        assertTrue(TeamSyncEngine.isHttpsUrl("https://hooks.example.com/v1/inspections"))
    }

    @Test
    fun enterpriseEndpointsRejectIpv6UniqueLocalLinkLocalAndMappedPrivate() {
        // IPv6 ULA fc00::/7, link-local fe80::/10, IPv4-mapped private, IPv6 unspecified/loopback.
        assertFalse(TeamSyncEngine.isHttpsUrl("https://[fc00::1]/hook"))
        assertFalse(TeamSyncEngine.isHttpsUrl("https://[fd12:3456::1]/hook"))
        assertFalse(TeamSyncEngine.isHttpsUrl("https://[fe80::1]/hook"))
        assertFalse(TeamSyncEngine.isHttpsUrl("https://[::ffff:127.0.0.1]/hook"))
        assertFalse(TeamSyncEngine.isHttpsUrl("https://[::ffff:10.0.0.1]/hook"))
        assertFalse(TeamSyncEngine.isHttpsUrl("https://[::ffff:192.168.1.1]/hook"))
        assertFalse(TeamSyncEngine.isHttpsUrl("https://[::ffff:169.254.169.254]/latest"))
        // Public IPv6 stays allowed.
        assertTrue(TeamSyncEngine.isHttpsUrl("https://[2606:4700:4700::1111]/hook"))

        // Pure byte helpers.
        assertTrue(TeamSyncEngine.isBlockedIpv4Bytes(byteArrayOf(10, 0, 0, 1)))
        assertTrue(TeamSyncEngine.isBlockedIpv4Bytes(byteArrayOf(172.toByte(), 16, 0, 1)))
        assertTrue(TeamSyncEngine.isBlockedIpv4Bytes(byteArrayOf(192.toByte(), 168.toByte(), 1, 1)))
        assertTrue(TeamSyncEngine.isBlockedIpv4Bytes(byteArrayOf(100, 64, 0, 1)))
        assertFalse(TeamSyncEngine.isBlockedIpv4Bytes(byteArrayOf(93, 184.toByte(), 216.toByte(), 34)))
        val ula = ByteArray(16).also { it[0] = 0xfd.toByte() }
        assertTrue(TeamSyncEngine.isBlockedIpv6Bytes(ula))
        val publicV6 = ByteArray(16).also { it[0] = 0x26; it[1] = 0x06 }
        assertFalse(TeamSyncEngine.isBlockedIpv6Bytes(publicV6))
    }

    @Test
    fun restSyncPayloadCarriesRealEquipmentAndInspectionData() {
        val equipment = EquipmentItem(
            id = 3L,
            tagId = "FE-9",
            locationDescription = "East Wing",
            equipmentType = "10lb ABC Dry Chemical",
            assignedChecklist = "Fire Extinguisher",
            nextReviewTimestamp = 1_900_000_000_000L
        )
        val inspection = InspectionRecord(
            syncId = "sync-abc",
            equipmentId = 3L,
            timestamp = 1_800_000_000_000L,
            isPressureOk = true,
            isHoseIntact = true,
            isPinSealed = true,
            isSignagePresent = false,
            isAccessUnobstructed = true,
            overallStatus = "DEFICIENT",
            notes = "Signage missing",
            checklistName = "NFPA 10 5-Point Protocol",
            checklistSummary = "Deficiencies recorded",
            signaturePath = ""
        )
        val payload = TeamSyncEngine.buildRestSyncPayload(
            deviceId = "dev-1",
            allEquipment = listOf(equipment),
            equipmentById = mapOf(3L to equipment),
            allInspections = listOf(inspection),
            nowMillis = 1234L,
            syncId = "request-id"
        )
        assertEquals(TeamSyncEngine.REST_SYNC_SCHEMA, payload.getString("schema"))
        assertEquals("request-id", payload.getString("syncId"))
        assertEquals("dev-1", payload.getString("deviceId"))
        assertEquals(1, payload.getJSONObject("counts").getInt("equipment"))
        assertEquals(1, payload.getJSONObject("counts").getInt("inspections"))
        val eq = payload.getJSONArray("equipment").getJSONObject(0)
        assertEquals("FE-9", eq.getString("tagId"))
        assertEquals("East Wing", eq.getString("locationDescription"))
        val ins = payload.getJSONArray("inspections").getJSONObject(0)
        assertEquals("sync-abc", ins.getString("syncId"))
        assertEquals("FE-9", ins.getString("equipmentTag"))
        assertEquals("DEFICIENT", ins.getString("overallStatus"))
        assertFalse(ins.getBoolean("isSignagePresent"))
        assertEquals("Signage missing", ins.getString("notes"))
    }

    @Test
    fun hmacSignatureIsDeterministicAndSecretDependent() {
        val body = "{\"hello\":\"world\"}"
        val a = TeamSyncEngine.hmacSha256Hex(body, "secret-1")
        val b = TeamSyncEngine.hmacSha256Hex(body, "secret-1")
        val c = TeamSyncEngine.hmacSha256Hex(body, "secret-2")
        assertEquals(64, a.length)
        assertEquals(a, b)
        assertNotEquals(a, c)
    }

    @Test
    fun legacySyncIdIsDeterministicSoReimportIsIdempotent() {
        val a = TeamSyncEngine.deriveLegacySyncId("FE-1", 1234L, "PASSED", "Checklist", "note")
        val b = TeamSyncEngine.deriveLegacySyncId("fe-1", 1234L, "PASSED", "Checklist", "note")
        val c = TeamSyncEngine.deriveLegacySyncId("FE-1", 1235L, "PASSED", "Checklist", "note")
        assertEquals(a, b)
        assertNotEquals(a, c)
    }

    @Test
    fun backlogRetentionIsBoundedForCloudBackupRetries() {
        assertTrue(TeamSyncEngine.shouldRetryBackup(0))
        assertTrue(TeamSyncEngine.shouldRetryBackup(TeamSyncEngine.MAX_BACKUP_RETRY_ATTEMPTS - 1))
        assertFalse(TeamSyncEngine.shouldRetryBackup(TeamSyncEngine.MAX_BACKUP_RETRY_ATTEMPTS))
        assertFalse(TeamSyncEngine.shouldRetryBackup(TeamSyncEngine.MAX_BACKUP_RETRY_ATTEMPTS + 3))
    }

    @Test
    fun packageIncludesInspectorProfileWhenProvided() {
        val profile = com.safetylog.app.data.model.InspectorProfile(
            companyName = "Acme Safety",
            inspectorName = "Dana Inspector",
            certificationNumber = "CERT-42",
            contactEmail = "dana@example.com",
            contactPhone = "555-0100"
        )
        val root = TeamSyncEngine.buildPackageJson(
            allEquipment = emptyList(),
            equipmentById = emptyMap(),
            allInspections = emptyList(),
            organizationId = "ORG",
            cryptoMode = "passphrase",
            profile = profile
        )
        val out = root.getJSONObject("inspectorProfile")
        assertEquals("Acme Safety", out.getString("companyName"))
        assertEquals("Dana Inspector", out.getString("inspectorName"))
        assertEquals("CERT-42", out.getString("certificationNumber"))
        // Without a profile (legacy exports or no stored row) the key is simply absent.
        val legacy = TeamSyncEngine.buildPackageJson(
            allEquipment = emptyList(),
            equipmentById = emptyMap(),
            allInspections = emptyList(),
            organizationId = "ORG",
            cryptoMode = "passphrase"
        )
        assertFalse(legacy.has("inspectorProfile"))
    }
}
