package com.safetylog.app.data.auth

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AccountDeletionClientTest {

    @Test
    fun successfulResponseParsesDeletionCounts() {
        val outcome = AuthorizationApi.parseAccountDeletionResponse(
            200,
            "{\"ok\":true,\"deleted\":{\"credential\":true,\"role\":true,\"entitlement\":true,\"rosterMember\":false,\"bindings\":2}}"
        )
        assertTrue(outcome is AccountDeletionOutcome.Deleted)
        val deleted = outcome as AccountDeletionOutcome.Deleted
        assertTrue(deleted.credential)
        assertTrue(deleted.role)
        assertTrue(deleted.entitlement)
        assertEquals(false, deleted.rosterMember)
        assertEquals(2, deleted.bindings)
    }

    @Test
    fun tombstone401IsDistinctFromGenericUnauthorized() {
        val already = AuthorizationApi.parseAccountDeletionResponse(
            401,
            "{\"error\":\"account_deleted\",\"message\":\"Account was deleted\"}"
        )
        assertEquals(AccountDeletionOutcome.AlreadyDeleted, already)

        val unauthorized = AuthorizationApi.parseAccountDeletionResponse(
            401,
            "{\"error\":\"unauthorized\",\"message\":\"Invalid snapshot\"}"
        )
        assertTrue(unauthorized is AccountDeletionOutcome.HttpError)
        assertEquals(401, (unauthorized as AccountDeletionOutcome.HttpError).code)
    }

    @Test
    fun malformedOrServerErrorResponsesMapToErrorOutcomes() {
        assertTrue(AuthorizationApi.parseAccountDeletionResponse(200, null) is AccountDeletionOutcome.InvalidResponse)
        assertTrue(AuthorizationApi.parseAccountDeletionResponse(200, "{}") is AccountDeletionOutcome.InvalidResponse)
        val rateLimited = AuthorizationApi.parseAccountDeletionResponse(429, "{\"error\":\"rate_limited\"}")
        assertTrue(rateLimited is AccountDeletionOutcome.HttpError)
        assertEquals(429, (rateLimited as AccountDeletionOutcome.HttpError).code)
    }

    @Test
    fun apiDeleteAccountUsesDeleteOnAccountWithSnapshotBearerOnly() = runBlocking {
        var seenMethod: String? = null
        var seenPath: String? = null
        var seenBearer: String? = null
        var seenBody: String? = "unset"
        val transport = object : AuthorizationTransport {
            override suspend fun request(method: String, path: String, body: String?, bearer: String?): TransportResponse {
                seenMethod = method
                seenPath = path
                seenBearer = bearer
                seenBody = body
                return TransportResponse(200, "{\"ok\":true,\"deleted\":{\"credential\":true,\"role\":true,\"entitlement\":true,\"rosterMember\":false,\"bindings\":0}}")
            }
        }
        val outcome = AuthorizationApi(transport).deleteAccount("snapshot-token")
        assertTrue(outcome is AccountDeletionOutcome.Deleted)
        assertEquals("DELETE", seenMethod)
        assertEquals("/v1/account", seenPath)
        assertEquals("snapshot-token", seenBearer)
        assertEquals("no request body (no email parameter)", null, seenBody)
    }
}
