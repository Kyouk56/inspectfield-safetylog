package com.safetylog.app.data.auth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BillingAccountEmailTrackerTest {

    @Test
    fun pendingSignInEmailOverridesStalePreviousUserUntilPublishedThenCleared() {
        val tracker = BillingAccountEmailTracker()

        // Signed-in user A, no sign-in in progress: scope is A.
        assertEquals("a@example.com", tracker.resolve("a@example.com"))

        // A -> B sign-in validated: pending B overrides still-published A during store/hook.
        tracker.beginPending("b@example.com")
        assertEquals("pending sign-in account must win over stale previous user", "b@example.com", tracker.resolve("a@example.com"))

        // Publish B + clear pending: scope stays B from the published user.
        tracker.clearPending()
        assertEquals("b@example.com", tracker.resolve("b@example.com"))
    }

    @Test
    fun signedOutToSignInScopesToPendingInsteadOfNullAndBlankIsIgnored() {
        val tracker = BillingAccountEmailTracker()
        assertNull(tracker.resolve(null))
        tracker.beginPending("  b@example.com  ")
        assertEquals("b@example.com", tracker.resolve(null))

        // A blank pending email is not an override; published user is used.
        tracker.beginPending("   ")
        assertEquals("a@example.com", tracker.resolve("a@example.com"))
        assertNull(tracker.resolve(null))
    }
}
