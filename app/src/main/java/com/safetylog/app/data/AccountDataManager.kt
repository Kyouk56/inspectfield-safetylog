package com.safetylog.app.data

import android.content.Context
import com.safetylog.app.data.auth.AccountDeletionOutcome
import com.safetylog.app.data.auth.AuthRepository
import com.safetylog.app.data.auth.SecureTokenStorage
import com.safetylog.app.data.reminder.InspectionReminderManager
import com.safetylog.app.util.CrashLogVault
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Account-deletion + local vault reset entry points for the Settings screen.
 *
 * [deleteAccountAndClearLocalData] deletes the server account with the signed snapshot and,
 * only when the server confirms deletion (or reports an active account_deleted tombstone),
 * wipes local data. [clearLocalData] alone is the "Clear Local Data" action.
 *
 * Never called automatically; the Settings UI must confirm with the user before invoking.
 */
class AccountDataManager(
    private val context: Context,
    private val database: SafetyLogDatabase,
    private val authRepository: AuthRepository,
    private val reminderManager: InspectionReminderManager,
    private val secureTokenStorage: SecureTokenStorage
) {

    /**
     * Deletes the server account and clears all local account data on success. Returns the
     * server outcome; on failure (network/HTTP/invalid) local data is left intact so the
     * user can retry.
     */
    suspend fun deleteAccountAndClearLocalData(): AccountDeletionOutcome = withContext(Dispatchers.IO) {
        val outcome = authRepository.deleteAccount()
        when (outcome) {
            is AccountDeletionOutcome.Deleted, AccountDeletionOutcome.AlreadyDeleted -> {
                clearLocalData()
                outcome
            }
            else -> outcome
        }
    }

    /**
     * Clears local account data: notification alarms + reminder state, auth session/billing
     * state (via signOut), every Room table (profiles/equipment/inspections), signature/photo
     * files, PDF/sync/diagnostic caches, the failed-dispatch outbox, free-quota counter,
     * the dedicated sync token and the crash-log vault.
     *
     * App-global appearance preferences (theme/mode) are intentionally NOT deleted.
     */
    suspend fun clearLocalData() = withContext(Dispatchers.IO) {
        // Cancel every scheduled reminder alarm before the DB is emptied.
        ignoreFailure {
            val all = database.equipmentDao().getAllEquipment()
            all.forEach { equipment -> reminderManager.cancelReminder(equipment.id) }
        }

        // Revokes the session, clears the secure token/session snapshot and resets per-account
        // billing/team/webhook state through AuthRepository.onAccountStateReset.
        ignoreFailure { authRepository.signOut() }

        // Empty every Room table (inspector_profiles, equipment_items, inspection_records).
        ignoreFailure { database.clearAllTables() }

        // App-private media and generated caches.
        ignoreFailure { deleteChildren(File(context.filesDir, "signatures")) }
        ignoreFailure { deleteChildren(File(context.filesDir, "photos")) }
        ignoreFailure { deleteChildren(File(context.cacheDir, "pdf")) }
        ignoreFailure { deleteChildren(File(context.cacheDir, "sync_exports")) }
        ignoreFailure { deleteChildren(File(context.cacheDir, "diagnostics")) }

        // Vault-scoped preferences (sync endpoint/outbox, reminder fired state, quota counter,
        // per-install notification token). Theme preferences are separate and kept.
        ACCOUNT_PREFS.forEach { name ->
            ignoreFailure {
                context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
            }
        }

        // Dedicated enterprise sync token (encrypted secure prefs); keep user/device config.
        ignoreFailure { secureTokenStorage.setSyncToken(null) }

        // Crash diagnostics vault.
        ignoreFailure { CrashLogVault.clearVault(context) }
    }

    private inline fun ignoreFailure(block: () -> Unit) {
        try {
            block()
        } catch (_: Exception) {
            // Best-effort cleanup step; keep clearing the remaining categories.
        }
    }

    private fun deleteChildren(dir: File) {
        if (!dir.exists() || !dir.isDirectory) return
        dir.listFiles()?.forEach { child ->
            ignoreFailure {
                if (child.isDirectory) child.deleteRecursively() else child.delete()
            }
        }
    }

    companion object {
        /** SharedPreferences files owned by account/vault data (theme prefs excluded). */
        internal val ACCOUNT_PREFS = listOf(
            "safetylog_sync_prefs",
            "safetylog_sync_outbox",
            "safetylog_reminder_state",
            "safetylog_quota_prefs",
            "safetylog_internal_tokens"
        )
    }
}
