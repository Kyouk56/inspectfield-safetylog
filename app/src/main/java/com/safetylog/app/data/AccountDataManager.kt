package com.safetylog.app.data

import android.content.Context
import com.safetylog.app.data.auth.AccountDeletionOutcome
import com.safetylog.app.data.auth.AuthRepository
import com.safetylog.app.data.auth.SecureTokenStorage
import com.safetylog.app.data.reminder.InspectionReminderManager
import com.safetylog.app.util.CrashLogVault
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/** Structured result of wiping local account data: truthful partial-failure reporting. */
data class ClearLocalDataResult(
    val success: Boolean,
    val failures: List<String>
) {
    val partialFailure: Boolean get() = !success && failures.isNotEmpty()

    companion object {
        val SUCCESS = ClearLocalDataResult(success = true, failures = emptyList())
    }
}

/**
 * Result of "Delete Account & Data": the server outcome plus (only when the server confirmed
 * deletion) the local wipe result so a partial local failure is surfaced truthfully instead
 * of being reported as full success.
 */
data class AccountDeletionAndClearResult(
    val outcome: AccountDeletionOutcome,
    val localClear: ClearLocalDataResult?
) {
    /** True when the server confirmed the account is gone (incl. account_deleted tombstone). */
    val serverDeleted: Boolean
        get() = AccountDataManager.isAccountGone(outcome)
}

/**
 * Pure step-failure collector so local-wipe failure aggregation is unit-testable.
 * Cancellation propagates; any other exception records the step name as a failure.
 */
class LocalClearFailureCollector {
    @PublishedApi
    internal val failures = mutableListOf<String>()

    /**
     * Inline so suspend cleanup steps can be passed from a coroutine; cancellation propagates
     * while any other exception records the step name as a failure.
     */
    inline fun run(stepName: String, block: () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failures += stepName
        }
    }

    fun result(): ClearLocalDataResult =
        ClearLocalDataResult(success = failures.isEmpty(), failures = failures.toList())
}

/**
 * Account-deletion + local vault reset entry points for the Settings screen.
 *
 * [deleteAccountAndClearLocalData] deletes the server account with the signed snapshot and,
 * only when the server confirms deletion (or reports an active account_deleted tombstone),
 * wipes local data. [clearLocalData] alone is the "Clear Local Data" action. Both report
 * per-category failures instead of swallowing them.
 */
class AccountDataManager(
    private val context: Context,
    private val database: SafetyLogDatabase,
    private val authRepository: AuthRepository,
    private val reminderManager: InspectionReminderManager,
    private val secureTokenStorage: SecureTokenStorage,
    // Notified after the quota prefs are wiped so the dashboard counter refreshes immediately.
    private val onQuotaStoreCleared: () -> Unit = {}
) {

    /**
     * Deletes the server account and clears all local account data when the server confirms
     * deletion or reports the account_deleted tombstone (any status carrying that code).
     * On failure (network/HTTP/invalid) local data is left intact so the user can retry.
     */
    suspend fun deleteAccountAndClearLocalData(): AccountDeletionAndClearResult = withContext(Dispatchers.IO) {
        val outcome = authRepository.deleteAccount()
        if (isAccountGone(outcome)) {
            AccountDeletionAndClearResult(outcome, clearLocalData())
        } else {
            AccountDeletionAndClearResult(outcome, null)
        }
    }

    /**
     * Clears local account data: notification alarms + reminder state, auth session/billing
     * state (via signOut), every Room table (profiles/equipment/inspections), signature/photo
     * files, PDF/sync/diagnostic caches, the failed-dispatch outbox, free-quota counter,
     * the dedicated sync token and the crash-log vault.
     *
     * App-global appearance preferences (theme/mode) are intentionally NOT deleted.
     * Returns [ClearLocalDataResult] listing every step that failed so callers never claim
     * full success when something was left behind.
     */
    suspend fun clearLocalData(): ClearLocalDataResult = withContext(Dispatchers.IO) {
        val collector = LocalClearFailureCollector()

        // Cancel every scheduled reminder alarm before the DB is emptied. Each step has its
        // own collector category so a DB read failure does not skip notification cleanup.
        collector.run("reminders") {
            val all = database.equipmentDao().getAllEquipment()
            all.forEach { equipment -> reminderManager.cancelReminder(equipment.id) }
        }
        // Clear any posted reminder notification whose asset row is already gone.
        collector.run("notifications") { reminderManager.cancelAllNotifications() }

        // Revokes the session, clears the secure token/session snapshot and resets per-account
        // billing/team/webhook/sync state through AuthRepository.onAccountStateReset.
        collector.run("sign-out") { authRepository.signOut() }

        // Empty every Room table (inspector_profiles, equipment_items, inspection_records).
        collector.run("database") { database.clearAllTables() }

        // App-private media and generated caches.
        collector.run("signature files") { deleteChildrenOrThrow(File(context.filesDir, "signatures")) }
        collector.run("defect photos") { deleteChildrenOrThrow(File(context.filesDir, "photos")) }
        collector.run("pdf cache") { deleteChildrenOrThrow(File(context.cacheDir, "pdf")) }
        collector.run("sync exports") { deleteChildrenOrThrow(File(context.cacheDir, "sync_exports")) }
        collector.run("crash diagnostics") { deleteChildrenOrThrow(File(context.cacheDir, "diagnostics")) }

        // Vault-scoped preferences (sync endpoint/outbox, reminder fired state, quota counter,
        // per-install notification token). Theme preferences are separate and kept.
        ACCOUNT_PREFS.forEach { name ->
            collector.run("preferences ($name)") { clearPrefsOrThrow(name) }
        }
        collector.run("quota counter refresh") { onQuotaStoreCleared() }

        // Dedicated enterprise sync token (encrypted secure prefs); keep user/device config.
        collector.run("sync token") { secureTokenStorage.setSyncToken(null) }

        // Crash diagnostics vault.
        collector.run("crash vault") { CrashLogVault.clearVault(context) }

        collector.result()
    }

    private fun clearPrefsOrThrow(name: String) {
        val cleared = context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        if (!cleared) throw IOException("Failed to clear preferences: $name")
    }

    private fun deleteChildrenOrThrow(dir: File) {
        if (!dir.exists() || !dir.isDirectory) return
        dir.listFiles()?.forEach { child ->
            val deleted = if (child.isDirectory) child.deleteRecursively() else child.delete()
            if (!deleted && child.exists()) {
                throw IOException("Failed to delete ${child.name}")
            }
        }
    }

    companion object {
        /**
         * True when the server confirmed the account is gone: a confirmed deletion, an
         * AlreadyDeleted tombstone, or any HttpError carrying the account_deleted code/message.
         * The caller must then wipe local data (and the policy never claims "erased" without it).
         */
        internal fun isAccountGone(outcome: AccountDeletionOutcome): Boolean = when (outcome) {
            is AccountDeletionOutcome.Deleted, AccountDeletionOutcome.AlreadyDeleted -> true
            is AccountDeletionOutcome.HttpError ->
                outcome.errorCode == "account_deleted" || outcome.message == "account_deleted"
            else -> false
        }

        /** SharedPreferences files owned by account/vault data (theme prefs excluded). */
        internal val ACCOUNT_PREFS = listOf(
            "safetylog_sync_prefs",
            "safetylog_sync_outbox",
            "safetylog_reminder_state",
            "safetylog_quota_prefs",
            "safetylog_internal_tokens",
            // Includes the CrashLogVault cloud-telemetry opt-in preference (cleared with
            // the rest of the account/vault data; clearVault alone only removes logs).
            "safetylog_crash_vault"
        )
    }
}
