package com.safetylog.app.data.auth

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AssetAccessPolicyTest {

    @Test
    fun standardFreeUserCanRegisterAndManageAssets() {
        assertTrue(AuthorizationPolicy.canManageAssetsOnTier(UserRole.USER, SubscriptionTier.FREE, SubscriptionTier.FREE))
        assertTrue(AuthorizationPolicy.canDeleteAssetsOnTier(UserRole.USER, SubscriptionTier.FREE, SubscriptionTier.FREE))
    }

    @Test
    fun adFreeAndIndividualProUsersCanManageAssets() {
        for (tier in listOf(SubscriptionTier.AD_FREE, SubscriptionTier.INDIVIDUAL_PRO)) {
            assertTrue(AuthorizationPolicy.canManageAssetsOnTier(UserRole.USER, tier, tier))
            assertTrue(AuthorizationPolicy.canDeleteAssetsOnTier(UserRole.USER, tier, tier))
        }
    }

    @Test
    fun enterpriseSubordinateRoleRemainsRoleGated() {
        assertFalse(AuthorizationPolicy.canManageAssetsOnTier(UserRole.USER, SubscriptionTier.ENTERPRISE, SubscriptionTier.ENTERPRISE))
        assertFalse(AuthorizationPolicy.canDeleteAssetsOnTier(UserRole.USER, SubscriptionTier.ENTERPRISE, SubscriptionTier.ENTERPRISE))
        // Delinquent Enterprise org (effective FREE) must not open fleet editing to subordinate members.
        assertFalse(AuthorizationPolicy.canManageAssetsOnTier(UserRole.USER, SubscriptionTier.ENTERPRISE, SubscriptionTier.FREE))
        assertFalse(AuthorizationPolicy.canDeleteAssetsOnTier(UserRole.USER, SubscriptionTier.ENTERPRISE, SubscriptionTier.FREE))
    }

    @Test
    fun enterpriseManagersAdminsOwnersCanManageAssets() {
        for (role in listOf(UserRole.MANAGER, UserRole.ACCOUNT_ADMIN, UserRole.OWNER)) {
            assertTrue(AuthorizationPolicy.canManageAssetsOnTier(role, SubscriptionTier.ENTERPRISE, SubscriptionTier.ENTERPRISE))
            assertTrue(AuthorizationPolicy.canDeleteAssetsOnTier(role, SubscriptionTier.ENTERPRISE, SubscriptionTier.ENTERPRISE))
        }
    }

    @Test
    fun roleMatrixPropertiesAreUnchanged() {
        assertFalse(UserRole.USER.canManageAssets)
        assertFalse(UserRole.USER.canDeleteAssets)
        assertTrue(UserRole.MANAGER.canManageAssets)
        assertTrue(UserRole.MANAGER.canDeleteAssets)
    }

    @Test
    fun adFreeIsNotAProTierSoItKeepsTheFreeAssetQuota() {
        assertFalse(AuthorizationPolicy.isProTier(SubscriptionTier.AD_FREE))
        assertTrue(AuthorizationPolicy.isProTier(SubscriptionTier.INDIVIDUAL_PRO))
        assertTrue(AuthorizationPolicy.isProTier(SubscriptionTier.ENTERPRISE))
        // On a personal Ad-Free account a standard USER can still register assets, but the
        // callers pass isProUser=false so EntitlementManager enforces the 5/month free cap.
        assertTrue(
            AuthorizationPolicy.canManageAssetsOnTier(
                UserRole.USER,
                SubscriptionTier.AD_FREE,
                SubscriptionTier.AD_FREE
            )
        )
        // Quota progress reflects the asset allowance for both non-Pro tiers.
        val adFree = com.safetylog.app.ui.dashboard.DashboardUiState(
            effectiveTier = SubscriptionTier.AD_FREE,
            isProUser = false,
            assetRegistrationsThisMonth = 2,
            freeLimit = 5
        )
        org.junit.Assert.assertEquals(0.4f, adFree.monthlyProgressFraction, 0.0001f)
        val pro = com.safetylog.app.ui.dashboard.DashboardUiState(
            effectiveTier = SubscriptionTier.INDIVIDUAL_PRO,
            isProUser = true,
            assetRegistrationsThisMonth = 2,
            freeLimit = 5
        )
        org.junit.Assert.assertEquals(1f, pro.monthlyProgressFraction, 0.0001f)
    }
}
