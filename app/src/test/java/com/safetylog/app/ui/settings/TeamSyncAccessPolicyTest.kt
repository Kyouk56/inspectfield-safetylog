package com.safetylog.app.ui.settings

import com.safetylog.app.data.auth.UserRole
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TeamSyncAccessPolicyTest {

    @Test
    fun userRoleCannotManageTeamSyncEvenWhenTierAllowsSharing() {
        assertFalse(TeamSyncAccessPolicy.canManageTeamSync(UserRole.USER, canShareBetweenAccounts = true))
        assertFalse(TeamSyncAccessPolicy.canManageTeamSync(UserRole.USER, canShareBetweenAccounts = false))
    }

    @Test
    fun adminManagerOwnerCanManageTeamSyncOnlyWhenSharingTierIsActive() {
        listOf(UserRole.MANAGER, UserRole.ACCOUNT_ADMIN, UserRole.OWNER).forEach { role ->
            assertTrue(TeamSyncAccessPolicy.canManageTeamSync(role, canShareBetweenAccounts = true))
            assertFalse(TeamSyncAccessPolicy.canManageTeamSync(role, canShareBetweenAccounts = false))
        }
    }
}
