package com.safetylog.app.ui.settings

import com.safetylog.app.data.auth.UserRole

/** Pure access policy for privileged team-sync package/backup actions. */
object TeamSyncAccessPolicy {
    /** Export/Import of the whole team vault requires the paid sharing tier AND a settings admin role. */
    fun canManageTeamSync(userRole: UserRole, canShareBetweenAccounts: Boolean): Boolean =
        canShareBetweenAccounts && userRole.canManageSettings
}
