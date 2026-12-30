package com.safetylog.app.data.sync

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import androidx.room.withTransaction
import com.safetylog.app.data.auth.CompanyOAuthConfig
import com.safetylog.app.data.auth.EncryptedPayload
import com.safetylog.app.data.auth.SecureTokenStorage
import com.safetylog.app.data.SafetyLogDatabase
import com.safetylog.app.data.dao.EquipmentDao
import com.safetylog.app.data.dao.InspectionDao
import com.safetylog.app.data.dao.ProfileDao
import com.safetylog.app.data.model.EquipmentItem
import com.safetylog.app.data.model.InspectionRecord
import com.safetylog.app.data.model.InspectorProfile
import com.safetylog.app.data.reminder.InspectionReminderManager
import com.safetylog.app.domain.EntitlementManager
import com.safetylog.app.util.CachePruner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.Inet6Address
import java.net.URL
import java.text.SimpleDateFormat
import java.util.*
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Result of a team synchronization or package import/export operation
 */
sealed class SyncResult {
    data class Success(val message: String, val itemsCount: Int = 0) : SyncResult()
    data class Error(val error: String) : SyncResult()
}

/**
 * Dual Team Synchronization Engine supporting:
 * 1. Configurable Enterprise REST Sync API (for direct intranet/cloud server sync)
 * 2. Encrypted Air-Gapped Sync Packages (.safetylog.enc) for offline field sharing via Drive/Email/Local
 */
class TeamSyncEngine(
    private val context: Context,
    private val equipmentDao: EquipmentDao,
    private val inspectionDao: InspectionDao,
    private val secureStorage: SecureTokenStorage,
    private val database: SafetyLogDatabase? = null,
    private val profileDao: ProfileDao? = null,
    private val reminderManager: InspectionReminderManager? = null,
    private val entitlementManager: EntitlementManager? = null,
    // Snapshot-aware Pro entitlement; Pro imports do not consume the free asset counter.
    private val isProEntitlement: () -> Boolean = { false },
    // Role/plan permission for importing assets (personal tiers allow; Enterprise role matrix).
    private val canImportNewAssets: () -> Boolean = { true }
) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences("safetylog_sync_prefs", Context.MODE_PRIVATE)
    private val outboxPrefs: SharedPreferences =
        context.applicationContext.getSharedPreferences("safetylog_sync_outbox", Context.MODE_PRIVATE)
    // Serializes every read-modify-write of the outbox JSON (concurrent post-save writes/removals).
    private val outbox = LockedOutbox(
        readJson = { outboxPrefs.getString(OUTBOX_KEY, null) },
        writeJson = { outboxPrefs.edit().putString(OUTBOX_KEY, it).apply() }
    )

    companion object {
        private const val KEY_CUSTOM_REST_ENDPOINT = "sync_rest_endpoint"
        private const val KEY_LAST_SYNC_TIMESTAMP = "sync_last_timestamp"
        const val DEFAULT_REST_ENDPOINT = "https://api.safetylog.com/v1/sync"
        const val SYNC_FILE_EXTENSION = ".safetylog.enc"
        internal const val REST_SYNC_SCHEMA = "safetylog.enterprise.sync.v1"
        internal const val OUTBOX_KEY = "dispatch_outbox"
        internal const val MAX_CACHED_EXPORTS = 10
        internal const val CACHE_MAX_AGE_MS = 7L * 24L * 60L * 60L * 1000L
        internal const val KEY_PENDING_BACKUP_URI = "pending_backup_uri"
        internal const val KEY_PENDING_BACKUP_ATTEMPTS = "pending_backup_attempts"
        internal const val MAX_BACKUP_RETRY_ATTEMPTS = 5

        /** Bounded retry: a persistently failing cloud backup is retried at most this many times. */
        internal fun shouldRetryBackup(attempts: Int): Boolean = attempts < MAX_BACKUP_RETRY_ATTEMPTS

        /**
         * Number of genuinely NEW assets a package import would create: tags are normalized
         * (trim + uppercase), blanks ignored, duplicates collapsed, and tags already present
         * on the device excluded (updates never consume the free asset-registration quota).
         */
        internal fun countNewImportTags(packageTags: List<String>, existingTags: Set<String>): Int {
            val normalizedExisting = existingTags.map { it.trim().uppercase() }.toSet()
            return packageTags.map { it.trim().uppercase() }
                .filter { it.isNotBlank() && it !in normalizedExisting }
                .toSet()
                .size
        }

        /**
         * Enterprise sync/webhook endpoints must always use TLS and must not target
         * loopback/private/unique-local/link-local/unspecified addresses.
         */
        internal fun isHttpsUrl(url: String): Boolean {
            val trimmed = url.trim()
            if (!trimmed.startsWith("https://", ignoreCase = true)) return false
            return try {
                // URI.host keeps IPv6 brackets ("[::1]"); strip them before the address checks.
                val host = java.net.URI(trimmed).host?.lowercase()?.removePrefix("[")?.removeSuffix("]") ?: return false
                if (host.isBlank()) return false
                if (host == "localhost" || host == "127.0.0.1" || host == "::1") return false
                if (host.endsWith(".local") || host.endsWith(".internal")) return false
                // Reject loopback/private/link-local/unspecified addresses (covers 0.0.0.0 and ::).
                val ip = try { java.net.InetAddress.getByName(host) } catch (_: Exception) { null }
                if (ip != null) {
                    if (ip.isLoopbackAddress || ip.isLinkLocalAddress || ip.isSiteLocalAddress || ip.isAnyLocalAddress) return false
                    val bytes = ip.address
                    if (bytes.size == 4 && isBlockedIpv4Bytes(bytes)) return false
                    if (bytes.size == 16 && isBlockedIpv6Bytes(bytes)) return false
                }
                true
            } catch (_: Exception) {
                false
            }
        }

        /** Loopback / private / link-local / CGNAT / multicast / reserved IPv4 ranges. */
        internal fun isBlockedIpv4Bytes(b: ByteArray): Boolean {
            if (b.size != 4) return false
            val a = b[0].toInt() and 0xff
            val second = b[1].toInt() and 0xff
            return a == 0 || a == 10 || a == 127 ||
                (a == 172 && second in 16..31) ||
                (a == 192 && second == 168) ||
                (a == 169 && second == 254) ||
                (a == 100 && second in 64..127) ||
                a >= 224
        }

        /** IPv6 unique-local fc00::/7, link-local fe80::/10, and blocked IPv4-mapped forms. */
        internal fun isBlockedIpv6Bytes(bytes: ByteArray): Boolean {
            if (bytes.size != 16) return false
            val b0 = bytes[0].toInt() and 0xff
            val b1 = bytes[1].toInt() and 0xff
            // Unique local fc00::/7
            if ((b0 and 0xFE) == 0xFC) return true
            // Link-local fe80::/10
            if (b0 == 0xFE && (b1 and 0xC0) == 0x80) return true
            // Unspecified :: and loopback ::1
            if ((0..14).all { bytes[it].toInt() == 0 } && (bytes[15].toInt() == 0 || bytes[15].toInt() == 1)) return true
            val firstTenZero = (0..9).all { bytes[it].toInt() == 0 }
            val mapped = (bytes[10].toInt() and 0xff) == 0xff && (bytes[11].toInt() and 0xff) == 0xff
            if (firstTenZero && mapped) return isBlockedIpv4Bytes(bytes.copyOfRange(12, 16))
            // IPv4-compatible ::a.b.c.d (deprecated) also maps to embedded IPv4
            if (firstTenZero && !mapped) return isBlockedIpv4Bytes(bytes.copyOfRange(12, 16))
            return false
        }

        internal fun hmacSha256Hex(body: String, secret: String): String {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
            return mac.doFinal(body.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        }

        /**
         * Deterministic sync id for legacy packages that omitted syncId, so re-importing the
         * same legacy package updates the same row instead of duplicating it.
         */
        internal fun deriveLegacySyncId(
            equipmentTag: String,
            timestamp: Long,
            overallStatus: String,
            checklistName: String,
            notes: String
        ): String {
            val seed = "legacy|${equipmentTag.trim().uppercase()}|$timestamp|$overallStatus|$checklistName|$notes"
            return UUID.nameUUIDFromBytes(seed.toByteArray(Charsets.UTF_8)).toString()
        }

        /**
         * Truthful Enterprise REST sync payload: a real snapshot of local equipment and
         * inspection records (same field shape as the export package plus counts/schema).
         */
        internal fun buildRestSyncPayload(
            deviceId: String,
            allEquipment: List<EquipmentItem>,
            equipmentById: Map<Long, EquipmentItem>,
            allInspections: List<InspectionRecord>,
            nowMillis: Long,
            syncId: String
        ): JSONObject = JSONObject().apply {
            put("schema", REST_SYNC_SCHEMA)
            put("syncId", syncId)
            put("deviceId", deviceId)
            put("generatedAt", nowMillis)
            put("counts", JSONObject().apply {
                put("equipment", allEquipment.size)
                put("inspections", allInspections.size)
            })
            val eqArray = JSONArray()
            allEquipment.forEach { eq ->
                eqArray.put(JSONObject().apply {
                    put("tagId", eq.tagId)
                    put("locationDescription", eq.locationDescription)
                    put("equipmentType", eq.equipmentType)
                    put("serialNumber", eq.serialNumber)
                    put("installDate", eq.installDate)
                    put("assignedChecklist", eq.assignedChecklist)
                    put("reviewFrequency", eq.reviewFrequency)
                    put("assignedReviewDate", eq.assignedReviewDate)
                    put("assignedReviewTime", eq.assignedReviewTime)
                    put("nextReviewTimestamp", eq.nextReviewTimestamp)
                    put("reminderEnabled", eq.reminderEnabled)
                    put("reminderLeadDays", eq.reminderLeadDays)
                })
            }
            put("equipment", eqArray)
            val insArray = JSONArray()
            allInspections.forEach { ins ->
                insArray.put(JSONObject().apply {
                    put("syncId", ins.syncId)
                    put("equipmentTag", equipmentById[ins.equipmentId]?.tagId ?: "")
                    put("timestamp", ins.timestamp)
                    put("isPressureOk", ins.isPressureOk)
                    put("isHoseIntact", ins.isHoseIntact)
                    put("isPinSealed", ins.isPinSealed)
                    put("isSignagePresent", ins.isSignagePresent)
                    put("isAccessUnobstructed", ins.isAccessUnobstructed)
                    put("overallStatus", ins.overallStatus)
                    put("notes", ins.notes ?: "")
                    put("checklistName", ins.checklistName)
                    put("checklistSummary", ins.checklistSummary)
                })
            }
            put("inspections", insArray)
        }

        /** Payload sent to the company webhook for a completed inspection. */
        internal fun buildInspectionWebhookPayload(
            inspection: InspectionRecord,
            equipment: EquipmentItem?,
            config: CompanyOAuthConfig
        ): JSONObject = JSONObject().apply {
            put("event", "inspection_completed")
            put("companyName", config.companyName)
            put("corporateDomain", config.corporateDomain)
            put("timestamp", inspection.timestamp)
            put("inspectionId", inspection.id)
            put("syncId", inspection.syncId)
            put("overallStatus", inspection.overallStatus)
            put("checklistName", inspection.checklistName)
            put("notes", inspection.notes ?: "")

            val equipObj = JSONObject().apply {
                put("tagId", equipment?.tagId ?: "")
                put("type", equipment?.equipmentType ?: "")
                put("location", equipment?.locationDescription ?: "")
                put("serialNumber", equipment?.serialNumber ?: "")
            }
            put("equipment", equipObj)

            val checksObj = JSONObject().apply {
                put("isPressureOk", inspection.isPressureOk)
                put("isHoseIntact", inspection.isHoseIntact)
                put("isPinSealed", inspection.isPinSealed)
                put("isSignagePresent", inspection.isSignagePresent)
                put("isAccessUnobstructed", inspection.isAccessUnobstructed)
            }
            put("itemChecks", checksObj)
        }

        /** Pure package builder so the exported shape can be tested without an Android Context. */
        internal fun buildPackageJson(
            allEquipment: List<EquipmentItem>,
            equipmentById: Map<Long, EquipmentItem>,
            allInspections: List<InspectionRecord>,
            organizationId: String,
            cryptoMode: String,
            profile: InspectorProfile? = null
        ): JSONObject = JSONObject().apply {
            put("version", PackageCrypto.ENVELOPE_VERSION)
            put("exportedAt", System.currentTimeMillis())
            put("organizationId", organizationId)
            put("cryptoMode", cryptoMode)
            if (profile != null) {
                put("inspectorProfile", JSONObject().apply {
                    put("companyName", profile.companyName)
                    put("inspectorName", profile.inspectorName)
                    put("certificationNumber", profile.certificationNumber)
                    put("contactEmail", profile.contactEmail)
                    put("contactPhone", profile.contactPhone)
                })
            }

            val eqArray = JSONArray()
            allEquipment.forEach { eq ->
                eqArray.put(JSONObject().apply {
                    put("tagId", eq.tagId)
                    put("locationDescription", eq.locationDescription)
                    put("equipmentType", eq.equipmentType)
                    put("serialNumber", eq.serialNumber)
                    put("installDate", eq.installDate)
                    put("assignedChecklist", eq.assignedChecklist)
                    put("reviewFrequency", eq.reviewFrequency)
                    put("assignedReviewDate", eq.assignedReviewDate)
                    put("assignedReviewTime", eq.assignedReviewTime)
                    put("nextReviewTimestamp", eq.nextReviewTimestamp)
                    put("reminderEnabled", eq.reminderEnabled)
                    put("reminderLeadDays", eq.reminderLeadDays)
                })
            }
            put("equipment", eqArray)

            val insArray = JSONArray()
            allInspections.forEach { ins ->
                insArray.put(JSONObject().apply {
                    put("syncId", ins.syncId)
                    put("equipmentTag", equipmentById[ins.equipmentId]?.tagId ?: "")
                    put("timestamp", ins.timestamp)
                    put("isPressureOk", ins.isPressureOk)
                    put("isHoseIntact", ins.isHoseIntact)
                    put("isPinSealed", ins.isPinSealed)
                    put("isSignagePresent", ins.isSignagePresent)
                    put("isAccessUnobstructed", ins.isAccessUnobstructed)
                    put("overallStatus", ins.overallStatus)
                    put("notes", ins.notes ?: "")
                    put("checklistName", ins.checklistName)
                    put("checklistSummary", ins.checklistSummary)
                })
            }
            put("inspections", insArray)
        }
    }

    /**
     * Null-safe string extraction: JSONObject.NULL and missing keys never become the
     * literal string "null".
     */
    private fun JSONObject.safeString(key: String, default: String = ""): String {
        val value = opt(key)
        if (value == null || value === JSONObject.NULL) return default
        val text = value.toString()
        return if (text == "null") default else text
    }

    fun getCustomRestEndpoint(): String {
        return prefs.getString(KEY_CUSTOM_REST_ENDPOINT, DEFAULT_REST_ENDPOINT) ?: DEFAULT_REST_ENDPOINT
    }

    fun setCustomRestEndpoint(endpoint: String) {
        prefs.edit().putString(KEY_CUSTOM_REST_ENDPOINT, endpoint.trim()).apply()
    }

    fun getLastSyncDateFormatted(): String {
        val last = prefs.getLong(KEY_LAST_SYNC_TIMESTAMP, 0L)
        if (last <= 0L) return "Never"
        val df = SimpleDateFormat("MMM dd, yyyy HH:mm", Locale.US)
        return df.format(Date(last))
    }

    /**
     * Exports full facility state into an encrypted package. Supplying a passphrase creates a
     * portable envelope package that can be imported on a different device (D-06); omitting it
     * keeps the legacy device-bound Keystore format for local backups.
     */
    suspend fun exportEncryptedTeamPackage(passphrase: String? = null): Result<File> = withContext(Dispatchers.IO) {
        try {
            val allEquipment = equipmentDao.getAllEquipment()
            val equipmentById = allEquipment.associateBy { it.id }
            val records = inspectionDao.getInspectionsInRange(0L, Long.MAX_VALUE)
            val allInspections = records.filter { it.equipmentId in equipmentById }

            val rootJson = buildPackageJson(
                allEquipment = allEquipment,
                equipmentById = equipmentById,
                allInspections = allInspections,
                organizationId = secureStorage.loadUser()?.userId ?: "DEFAULT_ORG",
                cryptoMode = if (passphrase.isNullOrBlank()) "device" else "passphrase",
                profile = profileDao?.getProfileOnce()
            )

            val serialized = if (passphrase.isNullOrBlank()) {
                secureStorage.encryptData(rootJson.toString().toByteArray(Charsets.UTF_8)).toSerialized()
            } else {
                PackageCrypto.encrypt(rootJson.toString(), passphrase)
            }

            val syncDir = File(context.cacheDir, "sync_exports").apply { mkdirs() }
            CachePruner.prune(syncDir, MAX_CACHED_EXPORTS, CACHE_MAX_AGE_MS)
            val timeStamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val exportFile = File(syncDir, "SafetyLog_TeamSync_$timeStamp$SYNC_FILE_EXTENSION")
            FileOutputStream(exportFile).use { it.write(serialized.toByteArray(Charsets.UTF_8)) }

            prefs.edit().putLong(KEY_LAST_SYNC_TIMESTAMP, System.currentTimeMillis()).apply()
            Result.success(exportFile)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Imports a package, restoring equipment, reminder settings and inspection history.
     * Both the portable passphrase envelope and the legacy device-bound format are accepted.
     */
    suspend fun importEncryptedTeamPackage(
        packageContent: String,
        passphrase: String? = null
    ): SyncResult = withContext(Dispatchers.IO) {
        // Declared outside try: the race-rollback catch releases these reserved slots.
        var plannedNewCount = 0
        try {
            val content = packageContent.trim()
            val jsonStr = if (PackageCrypto.isEnvelope(content)) {
                if (passphrase.isNullOrBlank()) {
                    return@withContext SyncResult.Error("This package is passphrase-protected. Enter the package passphrase.")
                }
                PackageCrypto.decrypt(content, passphrase)
            } else {
                val payload = EncryptedPayload.fromSerialized(content)
                    ?: return@withContext SyncResult.Error("Invalid package format. Must be an encrypted SafetyLog package.")
                String(secureStorage.decryptData(payload), Charsets.UTF_8)
            }
            val rootJson = JSONObject(jsonStr)

            // Asset imports are gated the same way as manual asset management: personal
            // tiers allow any role; Enterprise organizations keep their role matrix.
            if (!canImportNewAssets()) {
                return@withContext SyncResult.Error("Your role or plan doesn't allow importing assets.")
            }
            val eqArray = rootJson.getJSONArray("equipment")
            val packageTags = (0 until eqArray.length()).map {
                eqArray.getJSONObject(it).safeString("tagId").trim().uppercase()
            }.filter { it.isNotBlank() }
            val isPro = isProEntitlement()
            val manager = entitlementManager
                ?: return@withContext SyncResult.Error("Import unavailable: quota accounting is not configured.")
            // Reserve how many genuinely NEW assets the package would create BEFORE writing
            // any rows: import must not bypass the Free plan's monthly new-asset allowance
            // (updates are always ok). Fail-closed: a later import failure can only consume
            // slots for this month, never let extra assets slip past the cap.
            plannedNewCount = 0
            if (!isPro) {
                // Re-check the import permission right before spending quota/reserving.
                if (!canImportNewAssets()) {
                    return@withContext SyncResult.Error("Your role or plan doesn't allow importing assets.")
                }
                val existingTags = packageTags
                    .filter { tag -> equipmentDao.getEquipmentByTag(tag) != null }
                    .toSet()
                plannedNewCount = countNewImportTags(packageTags, existingTags)
                val reserved = try {
                    manager.reserveEquipmentCreations(plannedNewCount, isProUser = false)
                } catch (e: Exception) {
                    return@withContext SyncResult.Error(
                        "Import blocked: could not reserve the monthly asset quota (${e.message ?: "storage error"})."
                    )
                }
                if (!reserved) {
                    val remaining = manager.getRemainingFreeAssetRegistrations(isProUser = false)
                    return@withContext SyncResult.Error(
                        "Import blocked: $plannedNewCount new assets exceed this month's Free plan allowance " +
                            "($remaining of ${manager.FREE_MONTHLY_LIMIT} new asset registrations remaining). " +
                            "Upgrade to Pro for unlimited asset registrations."
                    )
                }
            }

            var importedCount = 0
            var inspectionCount = 0
            var actualNewAssets = 0
            val importedEquipmentForReminders = mutableListOf<EquipmentItem>()

            (database ?: SafetyLogDatabase.getDatabase(context)).withTransaction {
                for (i in 0 until eqArray.length()) {
                    val obj = eqArray.getJSONObject(i)
                    // Normalise like the equipment form (trim + uppercase) so a lowercase legacy
                    // tag does not create a duplicate asset next to "FE-01".
                    val tagId = obj.safeString("tagId").trim().uppercase()
                    if (tagId.isBlank()) continue
                    val existing = equipmentDao.getEquipmentByTag(tagId)
                    val item = EquipmentItem(
                        id = existing?.id ?: 0L,
                        tagId = tagId,
                        locationDescription = obj.safeString("locationDescription", ""),
                        equipmentType = obj.safeString("equipmentType", "General Safety"),
                        serialNumber = obj.safeString("serialNumber", ""),
                        installDate = obj.safeString("installDate", ""),
                        assignedChecklist = obj.safeString("assignedChecklist", "Fire Extinguisher"),
                        reviewFrequency = obj.safeString("reviewFrequency", "Monthly"),
                        assignedReviewDate = obj.safeString("assignedReviewDate", ""),
                        assignedReviewTime = obj.safeString("assignedReviewTime", "09:00 AM"),
                        nextReviewTimestamp = obj.optLong("nextReviewTimestamp", 0L),
                        reminderEnabled = obj.optBoolean("reminderEnabled", true),
                        reminderLeadDays = obj.optInt("reminderLeadDays", 1)
                    )
                    val savedId = equipmentDao.upsertEquipment(item)
                    importedEquipmentForReminders.add(item.copy(id = existing?.id ?: savedId))
                    if (existing == null) actualNewAssets++
                    importedCount++
                }
                // Race guard: if an asset was deleted after the pre-check (so it became a
                // "new" row here) the reserved slots would under-count. Abort and roll back
                // instead of creating assets beyond the reserved allowance.
                if (!isPro && actualNewAssets > plannedNewCount) {
                    throw ImportQuotaRaceException()
                }

                // D-07: restore inspections, keyed by stable syncId so a repeat import is idempotent.
                // Legacy packages without syncId derive a deterministic id from the row content.
                val insArray = rootJson.optJSONArray("inspections") ?: JSONArray()
                for (i in 0 until insArray.length()) {
                    val obj = insArray.getJSONObject(i)
                    val tagId = obj.safeString("equipmentTag", "").trim().uppercase()
                    val equipment = equipmentDao.getEquipmentByTag(tagId) ?: continue
                    val timestamp = obj.optLong("timestamp", System.currentTimeMillis())
                    val overallStatus = obj.safeString("overallStatus", "PASSED")
                    val checklistName = obj.safeString("checklistName", "")
                    val notes = obj.safeString("notes", "")
                    val rawSyncId = obj.safeString("syncId").trim()
                    val syncId = rawSyncId.ifBlank {
                        deriveLegacySyncId(tagId, timestamp, overallStatus, checklistName, notes)
                    }
                    val existing = inspectionDao.getInspectionBySyncId(syncId)
                    val record = InspectionRecord(
                        id = existing?.id ?: 0L,
                        syncId = syncId,
                        equipmentId = equipment.id,
                        timestamp = timestamp,
                        isPressureOk = obj.optBoolean("isPressureOk"),
                        isHoseIntact = obj.optBoolean("isHoseIntact"),
                        isPinSealed = obj.optBoolean("isPinSealed"),
                        isSignagePresent = obj.optBoolean("isSignagePresent"),
                        isAccessUnobstructed = obj.optBoolean("isAccessUnobstructed"),
                        overallStatus = overallStatus,
                        notes = notes,
                        // Media files stay on the originating device; keep local paths on update.
                        photoUri = existing?.photoUri,
                        signaturePath = existing?.signaturePath.orEmpty(),
                        checklistName = checklistName,
                        checklistSummary = obj.safeString("checklistSummary", "")
                    )
                    if (existing != null) {
                        inspectionDao.updateInspection(record)
                    } else {
                        inspectionDao.insertInspection(record)
                    }
                    inspectionCount++
                }

                // Restore the inspector profile only when the local profile is blank/missing
                // (never overwrite credentials the user entered on this device).
                val exportedProfile = rootJson.optJSONObject("inspectorProfile")
                if (exportedProfile != null && profileDao != null) {
                    val local = profileDao.getProfileOnce()
                    val localBlank = local == null ||
                        (local.companyName.isBlank() && local.inspectorName.isBlank() &&
                            local.certificationNumber.isBlank() && local.contactEmail.isBlank() &&
                            local.contactPhone.isBlank())
                    if (localBlank) {
                        profileDao.upsertProfile(
                            InspectorProfile(
                                id = 1,
                                companyName = exportedProfile.safeString("companyName", ""),
                                inspectorName = exportedProfile.safeString("inspectorName", ""),
                                certificationNumber = exportedProfile.safeString("certificationNumber", ""),
                                contactEmail = exportedProfile.safeString("contactEmail", ""),
                                contactPhone = exportedProfile.safeString("contactPhone", "")
                            )
                        )
                    }
                }

                prefs.edit().putLong(KEY_LAST_SYNC_TIMESTAMP, System.currentTimeMillis()).apply()
            }

            // New-asset quota slots were already reserved before the transaction (Pro imports
            // don't consume the free counter). Inspections are unlimited and aren't counted.

            // Schedule reminders for imported assets (including overdue ones, which follow up daily).
            try {
                importedEquipmentForReminders
                    .filter { it.reminderEnabled && it.nextReviewTimestamp > 0L }
                    .forEach { reminderManager?.scheduleReminder(it) }
            } catch (_: Exception) {}

            SyncResult.Success(
                "Synced $importedCount assets and $inspectionCount inspections into the compliance vault.",
                importedCount + inspectionCount
            )
        } catch (_: ImportQuotaRaceException) {
            // The DB transaction rolled back, so return the pre-reserved slots for this month.
            runCatching { entitlementManager?.releaseEquipmentCreations(plannedNewCount) }
            SyncResult.Error("Import blocked: assets changed while importing. Retry the import.")
        } catch (e: Exception) {
            SyncResult.Error("Decryption/Import Failed: ${e.localizedMessage ?: "Corrupted file, wrong passphrase or mismatched keys"}")
        }
    }

    /** Thrown inside the import transaction when new rows exceed the pre-reserved quota slots. */
    private class ImportQuotaRaceException : Exception()

    /** Dedicated per-integration Enterprise REST sync token (never a user session token). */
    fun setEnterpriseSyncToken(token: String?) {
        secureStorage.setSyncToken(token)
    }

    fun hasEnterpriseSyncToken(): Boolean = !secureStorage.getSyncToken().isNullOrBlank()

    /**
     * Synchronizes the local vault with an Enterprise REST endpoint via JSON POST.
     * Sends a real payload (equipment + inspection records with sync ids/checks) and
     * authenticates only with the dedicated sync token (HMAC-signed body), never the
     * user's session/Google tokens. Last-sync is stamped only on a real 2xx delivery.
     */
    suspend fun syncWithEnterpriseRestServer(): SyncResult = withContext(Dispatchers.IO) {
        val endpoint = getCustomRestEndpoint()
        if (!isHttpsUrl(endpoint)) {
            return@withContext SyncResult.Error("Endpoint must use HTTPS.")
        }
        var conn: HttpURLConnection? = null
        try {
            val allEquipment = equipmentDao.getAllEquipment()
            val equipmentById = allEquipment.associateBy { it.id }
            val allInspections = inspectionDao.getInspectionsInRange(0L, Long.MAX_VALUE)
                .filter { it.equipmentId in equipmentById }
            val payload = buildRestSyncPayload(
                deviceId = secureStorage.getDeviceId(),
                allEquipment = allEquipment,
                equipmentById = equipmentById,
                allInspections = allInspections,
                nowMillis = System.currentTimeMillis(),
                syncId = UUID.randomUUID().toString()
            )
            val body = payload.toString()
            val syncToken = secureStorage.getSyncToken()?.trim().orEmpty()

            val url = URL(endpoint)
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 8000
                readTimeout = 8000
                instanceFollowRedirects = false
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("User-Agent", "SafetyLog-Enterprise-Sync/1.0")
                setRequestProperty("X-SafetyLog-Schema", REST_SYNC_SCHEMA)
                if (syncToken.isNotEmpty()) {
                    setRequestProperty("Authorization", "Bearer $syncToken")
                    // HMAC of the exact body with the dedicated sync secret lets the server
                    // verify integrity without ever seeing the user's Google/session tokens.
                    setRequestProperty("X-SafetyLog-Signature", "sha256=${hmacSha256Hex(body, syncToken)}")
                }
            }

            conn.outputStream.use { os ->
                os.write(body.toByteArray(Charsets.UTF_8))
            }

            val code = conn.responseCode
            if (code in 200..299) {
                prefs.edit().putLong(KEY_LAST_SYNC_TIMESTAMP, System.currentTimeMillis()).apply()
                SyncResult.Success(
                    "Synced ${allEquipment.size} assets and ${allInspections.size} inspections to $endpoint (HTTP $code)",
                    allEquipment.size + allInspections.size
                )
            } else {
                SyncResult.Error("Enterprise server responded with HTTP $code. Check server endpoint.")
            }
        } catch (e: Exception) {
            SyncResult.Error("REST Sync error: ${e.localizedMessage ?: "Unable to reach server"}")
        } finally {
            conn?.disconnect()
        }
    }

    /**
     * Tests a corporate webhook endpoint by sending a lightweight ping payload
     */
    suspend fun testWebhookEndpoint(webhookUrl: String, secretToken: String): Result<String> = withContext(Dispatchers.IO) {
        if (webhookUrl.isBlank()) {
            return@withContext Result.failure(IllegalArgumentException("Webhook URL cannot be blank."))
        }
        if (!isHttpsUrl(webhookUrl)) {
            return@withContext Result.failure(IllegalArgumentException("Webhook URL must use HTTPS."))
        }
        val startTime = System.currentTimeMillis()
        var conn: HttpURLConnection? = null
        try {
            val url = URL(webhookUrl.trim())
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 7000
                readTimeout = 7000
                instanceFollowRedirects = false
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("User-Agent", "SafetyLog-Enterprise-Webhook/1.0")
                setRequestProperty("X-SafetyLog-Event", "ping")
                if (secretToken.isNotBlank()) {
                    setRequestProperty("Authorization", "Bearer ${secretToken.trim()}")
                }
            }

            val testPayload = JSONObject().apply {
                put("event", "ping")
                put("source", "SafetyLog Enterprise Hub")
                put("deviceId", secureStorage.getDeviceId())
                put("timestamp", System.currentTimeMillis())
            }

            conn.outputStream.use { os ->
                os.write(testPayload.toString().toByteArray(Charsets.UTF_8))
            }

            val code = conn.responseCode
            val latency = System.currentTimeMillis() - startTime
            if (code in 200..299) {
                Result.success("Webhook verified! Server responded HTTP $code in ${latency}ms")
            } else {
                Result.failure(Exception("Server returned HTTP $code. Verify endpoint permissions."))
            }
        } catch (e: Exception) {
            Result.failure(Exception("Connection failed (${e.localizedMessage ?: "timeout"}). Verify URL and server accessibility."))
        } finally {
            conn?.disconnect()
        }
    }

    /** POSTs [body] as JSON to an enterprise webhook; returns the HTTP outcome. */
    private suspend fun postWebhookJson(
        urlString: String,
        secret: String,
        eventType: String,
        body: String,
        failureLabel: String
    ): Result<String> = withContext(Dispatchers.IO) {
        if (urlString.isBlank()) {
            return@withContext Result.success("No webhook configured.")
        }
        if (!isHttpsUrl(urlString)) {
            return@withContext Result.failure(IllegalArgumentException("Webhook URL must use HTTPS."))
        }
        var conn: HttpURLConnection? = null
        try {
            val url = URL(urlString.trim())
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 8000
                readTimeout = 8000
                instanceFollowRedirects = false
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("User-Agent", "SafetyLog-Enterprise-Webhook/1.0")
                setRequestProperty("X-SafetyLog-Event", eventType)
                if (secret.isNotBlank()) {
                    setRequestProperty("Authorization", "Bearer ${secret.trim()}")
                    setRequestProperty("X-SafetyLog-Signature", "sha256=${hmacSha256Hex(body, secret.trim())}")
                }
            }
            conn.outputStream.use { os -> os.write(body.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            if (code in 200..299) {
                Result.success("$failureLabel (HTTP $code)")
            } else {
                Result.failure(Exception("Webhook server rejected payload with HTTP $code"))
            }
        } catch (e: Exception) {
            Result.failure(Exception("Webhook delivery error: ${e.localizedMessage ?: "unreachable"}"))
        } finally {
            conn?.disconnect()
        }
    }

    /**
     * Streams a completed inspection to the company's internal webhook endpoint
     */
    suspend fun dispatchInspectionToWebhook(
        inspection: InspectionRecord,
        equipment: EquipmentItem?,
        config: CompanyOAuthConfig
    ): Result<String> = withContext(Dispatchers.IO) {
        if (config.webhookUrl.isBlank()) {
            return@withContext Result.success("No webhook configured.")
        }
        val payload = buildInspectionWebhookPayload(inspection, equipment, config)
        postWebhookJson(
            urlString = config.webhookUrl,
            secret = config.webhookSecret,
            eventType = "inspection_completed",
            body = payload.toString(),
            failureLabel = "Dispatched to enterprise webhook"
        )
    }

    /**
     * Dispatches an inspection and persists it in the bounded retry outbox BEFORE the network
     * attempt (write-ahead), so process death or cancellation mid-request can never lose it.
     * A successful dispatch removes the queued copy for that stable syncId (deduped).
     */
    suspend fun dispatchInspectionWithOutbox(
        inspection: InspectionRecord,
        equipment: EquipmentItem?,
        config: CompanyOAuthConfig
    ): Result<String> = withContext(Dispatchers.IO) {
        if (config.webhookUrl.isBlank()) {
            return@withContext Result.success("No webhook configured.")
        }
        val id = inspection.syncId
        val body = buildInspectionWebhookPayload(inspection, equipment, config).toString()
        enqueueOutboxEntry(id, body)
        val result = postWebhookJson(
            urlString = config.webhookUrl,
            secret = config.webhookSecret,
            eventType = "inspection_completed",
            body = body,
            failureLabel = "Dispatched to enterprise webhook"
        )
        if (result.isSuccess) {
            removeOutboxEntry(id)
        }
        result
    }

    /** Number of failed inspection dispatches waiting for retry. */
    fun pendingOutboxCount(): Int = outbox.list().size

    private fun currentAccountEmail(): String =
        try { secureStorage.loadUser()?.email.orEmpty() } catch (_: Exception) { "" }

    internal fun enqueueOutboxEntry(id: String, payloadJson: String, owner: String = currentAccountEmail()) {
        outbox.enqueue(id, payloadJson, owner)
    }

    internal fun removeOutboxEntry(id: String) {
        outbox.remove(id)
    }

    /**
     * Retries queued inspection dispatches against [config] (the current company webhook).
     * Entries owned by a different/signed-out account are dropped (never dispatched to the
     * next account's endpoint). Successful entries are removed; failures remain queued.
     */
    suspend fun retryOutboxDispatches(config: CompanyOAuthConfig): Int = withContext(Dispatchers.IO) {
        if (config.webhookUrl.isBlank()) return@withContext 0
        val currentEmail = currentAccountEmail()
        // No signed-in account: do not dispatch account-tagged payloads anywhere.
        if (currentEmail.isBlank()) return@withContext 0
        val filtered = outbox.dropMismatchedOwners(currentEmail)
        val entries = SyncOutboxCodec.list(filtered)
        if (entries.isEmpty()) return@withContext 0
        var sent = 0
        for (entry in entries) {
            val result = postWebhookJson(
                urlString = config.webhookUrl,
                secret = config.webhookSecret,
                eventType = "inspection_completed",
                body = entry.payloadJson,
                failureLabel = "Retried enterprise webhook dispatch"
            )
            if (result.isSuccess) {
                removeOutboxEntry(entry.id)
                sent++
            }
        }
        sent
    }

    /** True when a cloud-drive backup failed and is queued for retry. */
    fun hasPendingBackup(): Boolean =
        !prefs.getString(KEY_PENDING_BACKUP_URI, null).isNullOrBlank()

    fun pendingBackupAttempts(): Int = prefs.getInt(KEY_PENDING_BACKUP_ATTEMPTS, 0)

    private fun queuePendingBackup(treeUriString: String) {
        if (treeUriString.isBlank()) return
        prefs.edit()
            .putString(KEY_PENDING_BACKUP_URI, treeUriString)
            .putInt(KEY_PENDING_BACKUP_ATTEMPTS, 0)
            .apply()
    }

    private fun clearPendingBackup() {
        prefs.edit()
            .remove(KEY_PENDING_BACKUP_URI)
            .remove(KEY_PENDING_BACKUP_ATTEMPTS)
            .apply()
    }

    private fun recordPendingBackupFailure() {
        val attempts = pendingBackupAttempts() + 1
        if (shouldRetryBackup(attempts)) {
            prefs.edit().putInt(KEY_PENDING_BACKUP_ATTEMPTS, attempts).apply()
        } else {
            // Bounded: stop retrying a backup that keeps failing (user can retry from Settings).
            clearPendingBackup()
        }
    }

    /**
     * Cloud backup with a persisted pending marker (write-ahead): a failed or interrupted
     * backup stays queued and is retried on the next save/startup up to
     * [MAX_BACKUP_RETRY_ATTEMPTS]. Success clears the marker.
     */
    suspend fun backupToCloudDriveFolderWithOutbox(treeUriString: String): Result<String> =
        withContext(Dispatchers.IO) {
            if (treeUriString.isBlank()) {
                return@withContext Result.failure(IllegalArgumentException("No cloud drive folder selected."))
            }
            val currentPending = prefs.getString(KEY_PENDING_BACKUP_URI, null)
            if (currentPending.isNullOrBlank() || currentPending != treeUriString) {
                queuePendingBackup(treeUriString)
            }
            val result = backupToCloudDriveFolder(treeUriString)
            if (result.isSuccess) clearPendingBackup() else recordPendingBackupFailure()
            result
        }

    /** Retries a queued failed cloud backup, if any; returns null when nothing is pending. */
    suspend fun retryPendingBackupIfAny(): Result<String>? = withContext(Dispatchers.IO) {
        val uri = prefs.getString(KEY_PENDING_BACKUP_URI, null)?.takeIf { it.isNotBlank() } ?: return@withContext null
        val result = backupToCloudDriveFolder(uri)
        if (result.isSuccess) clearPendingBackup() else recordPendingBackupFailure()
        result
    }

    /**
     * Exports and saves an encrypted backup package directly into the company's designated Google Drive / OneDrive folder
     * via Android Storage Access Framework (SAF) DocumentFile — costing $0.00 in cloud server infrastructure.
     */
    suspend fun backupToCloudDriveFolder(treeUriString: String): Result<String> = withContext(Dispatchers.IO) {
        if (treeUriString.isBlank()) {
            return@withContext Result.failure(IllegalArgumentException("No cloud drive folder selected."))
        }
        try {
            val treeUri = Uri.parse(treeUriString)
            val pickedDir = DocumentFile.fromTreeUri(context, treeUri)
                ?: return@withContext Result.failure(Exception("Unable to access cloud drive folder. Re-select folder permissions."))

            val exportResult = exportEncryptedTeamPackage()
            val exportFile = exportResult.getOrElse {
                return@withContext Result.failure(it)
            }

            val timeStamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val targetFileName = "SafetyLog_Vault_${timeStamp}$SYNC_FILE_EXTENSION"
            val newFile = pickedDir.createFile("application/octet-stream", targetFileName)
                ?: return@withContext Result.failure(Exception("Failed to create file in cloud drive folder."))

            context.contentResolver.openOutputStream(newFile.uri)?.use { os ->
                exportFile.inputStream().use { inputStream ->
                    inputStream.copyTo(os)
                }
            } ?: return@withContext Result.failure(Exception("Failed to open output stream to cloud drive."))

            Result.success("Encrypted backup saved to ${newFile.name ?: targetFileName} in cloud folder.")
        } catch (e: Exception) {
            Result.failure(Exception("Cloud Drive Sync failed: ${e.localizedMessage ?: "Permission denied"}"))
        }
    }

    /**
     * Synchronizes company team roster to the linked Google Drive / OneDrive folder via SAF DocumentFile at $0 developer server cost.
     */
    suspend fun saveTeamRosterToCloudDrive(
        treeUriString: String,
        members: List<com.safetylog.app.data.auth.TeamMember>
    ): Result<String> = withContext(Dispatchers.IO) {
        if (treeUriString.isBlank()) {
            return@withContext Result.failure(IllegalArgumentException("No cloud drive folder selected."))
        }
        try {
            val treeUri = Uri.parse(treeUriString)
            val pickedDir = DocumentFile.fromTreeUri(context, treeUri)
                ?: return@withContext Result.failure(Exception("Unable to access cloud drive folder."))

            val rosterJson = JSONObject().apply {
                put("version", 1)
                put("updatedAt", System.currentTimeMillis())
                put("totalMembers", members.size)
                put("activeMembers", members.count { it.isActive })
                val array = JSONArray()
                members.forEach { m ->
                    array.put(JSONObject().apply {
                        put("id", m.id)
                        put("email", m.email)
                        put("name", m.name)
                        put("role", m.role.name)
                        put("addedEpochMs", m.addedEpochMs)
                        put("isActive", m.isActive)
                    })
                }
                put("members", array)
            }

            val existingFile = pickedDir.findFile("SafetyLog_TeamRoster.json")
            val targetFile = existingFile ?: pickedDir.createFile("application/json", "SafetyLog_TeamRoster.json")
                ?: return@withContext Result.failure(Exception("Failed to create roster file in cloud drive."))

            context.contentResolver.openOutputStream(targetFile.uri, "wt")?.use { os ->
                os.write(rosterJson.toString(2).toByteArray(Charsets.UTF_8))
            } ?: return@withContext Result.failure(Exception("Failed to write roster to cloud drive."))

            Result.success("Team roster synchronized to cloud drive.")
        } catch (e: Exception) {
            Result.failure(Exception("Cloud drive roster sync error: ${e.localizedMessage ?: "Permission denied"}"))
        }
    }

    /**
     * Dispatches team roster updates to the company's internal webhook endpoint.
     */
    suspend fun dispatchTeamRosterToWebhook(
        config: CompanyOAuthConfig,
        members: List<com.safetylog.app.data.auth.TeamMember>,
        eventType: String = "roster_updated"
    ): Result<String> = withContext(Dispatchers.IO) {
        if (config.webhookUrl.isBlank()) {
            return@withContext Result.success("No webhook configured.")
        }
        if (!isHttpsUrl(config.webhookUrl)) {
            return@withContext Result.failure(IllegalArgumentException("Webhook URL must use HTTPS."))
        }
        var conn: HttpURLConnection? = null
        try {
            val url = URL(config.webhookUrl.trim())
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 8000
                readTimeout = 8000
                instanceFollowRedirects = false
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("User-Agent", "SafetyLog-Enterprise-Webhook/1.0")
                setRequestProperty("X-SafetyLog-Event", eventType)
                if (config.webhookSecret.isNotBlank()) {
                    setRequestProperty("Authorization", "Bearer ${config.webhookSecret.trim()}")
                }
            }

            val payload = JSONObject().apply {
                put("event", eventType)
                put("companyName", config.companyName)
                put("corporateDomain", config.corporateDomain)
                put("timestamp", System.currentTimeMillis())
                put("totalMembers", members.size)
                put("activeMembers", members.count { it.isActive })

                val array = JSONArray()
                members.forEach { m ->
                    array.put(JSONObject().apply {
                        put("id", m.id)
                        put("email", m.email)
                        put("name", m.name)
                        put("role", m.role.name)
                        put("isActive", m.isActive)
                    })
                }
                put("members", array)
            }

            conn.outputStream.use { os ->
                os.write(payload.toString().toByteArray(Charsets.UTF_8))
            }

            val code = conn.responseCode
            if (code in 200..299) {
                Result.success("Roster update dispatched to webhook (HTTP $code)")
            } else {
                Result.failure(Exception("Webhook server returned HTTP $code"))
            }
        } catch (e: Exception) {
            Result.failure(Exception("Webhook delivery error: ${e.localizedMessage ?: "unreachable"}"))
        } finally {
            conn?.disconnect()
        }
    }
}

