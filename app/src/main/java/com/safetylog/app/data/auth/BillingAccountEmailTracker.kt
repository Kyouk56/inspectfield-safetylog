package com.safetylog.app.data.auth

/**
 * Tracks which account email billing callbacks/Play queries should scope to during sign-in.
 *
 * While a server-validated sign-in is being stored (before [AuthRepository] publishes the new
 * user), a *pending* email overrides the previously signed-in (or null) user so
 * `onSnapshotStored -> queryPurchases` and rejection scoping target the new account. The
 * pending override is set only after the server validated the sign-in and cleared after the
 * new user is published, so failed sign-ins never touch it.
 */
internal class BillingAccountEmailTracker {

    @Volatile
    private var pending: String? = null

    fun beginPending(email: String) {
        pending = email.trim().takeIf { it.isNotBlank() }
    }

    fun clearPending() {
        pending = null
    }

    /** Pending sign-in candidate wins while set; otherwise the published user's email. */
    fun resolve(publishedUserEmail: String?): String? =
        pending ?: publishedUserEmail?.trim()?.takeIf { it.isNotBlank() }
}
