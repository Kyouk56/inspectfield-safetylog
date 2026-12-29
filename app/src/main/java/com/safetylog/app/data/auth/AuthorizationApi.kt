package com.safetylog.app.data.auth

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL

/** Small result type so callers can distinguish "server denied" from "server unreachable". */
sealed class ApiResult<out T> {
    data class Success<T>(val value: T) : ApiResult<T>()
    data class HttpError(val code: Int, val message: String, val errorCode: String? = null) : ApiResult<Nothing>()
    data class NetworkError(val error: Throwable) : ApiResult<Nothing>()
    data class InvalidResponse(val message: String) : ApiResult<Nothing>()
}

data class TransportResponse(val code: Int, val body: String?)

/** Distinct outcomes for self-service server account deletion (DELETE /v1/account). */
sealed class AccountDeletionOutcome {
    /** Server deleted the account (idempotent counts; booleans/counts only, no PII). */
    data class Deleted(
        val credential: Boolean,
        val role: Boolean,
        val entitlement: Boolean,
        val rosterMember: Boolean,
        val bindings: Int
    ) : AccountDeletionOutcome()

    /** 401 account_deleted: the account was already deleted (tombstone active). */
    data object AlreadyDeleted : AccountDeletionOutcome()

    data class HttpError(val code: Int, val message: String, val errorCode: String? = null) : AccountDeletionOutcome()
    data class NetworkError(val cause: Throwable) : AccountDeletionOutcome()
    data class InvalidResponse(val message: String) : AccountDeletionOutcome()
}

/** Injectable transport — keeps the API client unit-testable without a real server. */
interface AuthorizationTransport {
    suspend fun request(method: String, path: String, body: String?, bearer: String?): TransportResponse
}

/** Minimal HttpURLConnection transport; avoids adding an HTTP dependency to the app. */
class HttpAuthorizationTransport(baseUrl: String) : AuthorizationTransport {
    private val baseUrl: String = baseUrl.trim().trimEnd('/')

    /**
     * Whether the configured base URL is acceptable (HTTPS, or explicit loopback for local
     * development). Computed here so construction never throws: this object is built eagerly
     * at app start and a bad config must surface as an [ApiResult], not crash a coroutine.
     */
    val isSecureBaseUrl: Boolean = isAllowedAuthorizationUrl(this.baseUrl)

    override suspend fun request(method: String, path: String, body: String?, bearer: String?): TransportResponse =
        withContext(Dispatchers.IO) {
            if (!isSecureBaseUrl) throw IllegalArgumentException("Authorization transport requires HTTPS")
            val fullUrl = baseUrl + path
            val connection = URL(fullUrl).openConnection() as HttpURLConnection
            try {
                connection.instanceFollowRedirects = false
                connection.requestMethod = method
                connection.connectTimeout = 8_000
                connection.readTimeout = 8_000
                connection.setRequestProperty("Accept", "application/json")
                if (!bearer.isNullOrBlank()) connection.setRequestProperty("Authorization", "Bearer $bearer")
                if (body != null) {
                    connection.setRequestProperty("Content-Type", "application/json")
                    connection.doOutput = true
                    connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                }
                val code = connection.responseCode
                val stream = if (code in 200..299) connection.inputStream else connection.errorStream
                val text = stream?.bufferedReader()?.use(BufferedReader::readText)
                TransportResponse(code, text)
            } finally {
                connection.disconnect()
            }
        }

    companion object {
        /** HTTPS only; plain HTTP is tolerated solely for loopback development hosts. */
        internal fun isAllowedAuthorizationUrl(url: String): Boolean {
            val trimmed = url.trim()
            if (trimmed.isEmpty()) return false
            return try {
                val uri = java.net.URI(trimmed)
                val scheme = uri.scheme?.lowercase() ?: return false
                val host = (uri.host ?: return false).lowercase().removePrefix("[").removeSuffix("]")
                if (host.isBlank()) return false
                when (scheme) {
                    "https" -> true
                    "http" -> host == "localhost" || host == "127.0.0.1" || host == "::1"
                    else -> false
                }
            } catch (_: Exception) {
                false
            }
        }
    }
}

/** Typed client for the SafetyLog authorization worker. Never parses client-provided roles. */
class AuthorizationApi(private val transport: AuthorizationTransport) {

    /**
     * Exchanges a verified Google ID token for a signed snapshot. The server binds the
     * credential to the nonce the app generated for the sign-in request, so a blank nonce
     * can never verify; fail locally instead of sending a request that cannot pass.
     */
    suspend fun exchange(idToken: String, nonce: String): ApiResult<String> {
        if (nonce.isBlank()) {
            return ApiResult.InvalidResponse("Google sign-in nonce is required for token exchange")
        }
        val body = JSONObject()
            .put("idToken", idToken)
            .put("nonce", nonce)
            .toString()
        return safeRequest("POST", "/v1/auth/exchange", body, null)
    }

    suspend fun signInWithEmail(email: String, password: String): ApiResult<String> {
        val body = JSONObject()
            .put("email", email)
            .put("password", password)
            .toString()
        return safeRequest("POST", "/v1/auth/email", body, null)
    }

    suspend fun refresh(snapshot: String): ApiResult<String> =
        safeRequest("POST", "/v1/auth/refresh", null, snapshot)

    suspend fun updateTeam(members: List<TeamMember>, snapshot: String): ApiResult<String> {
        val array = org.json.JSONArray()
        members.forEach { member ->
            array.put(
                JSONObject()
                    .put("id", member.id)
                    .put("email", member.email)
                    .put("name", member.name)
                    .put("role", member.role.name)
                    .put("isActive", member.isActive)
                    .put("addedEpochMs", member.addedEpochMs)
            )
        }
        return safeRequest("PUT", "/v1/admin/team", JSONObject().put("members", array).toString(), snapshot)
    }

    suspend fun verifyPurchase(purchaseToken: String, productId: String, snapshot: String): ApiResult<String> {
        val body = JSONObject()
            .put("purchaseToken", purchaseToken)
            .put("productId", productId)
            .toString()
        return safeRequest("POST", "/v1/purchases/verify", body, snapshot)
    }

    /**
     * Self-service account deletion: DELETE /v1/account with the signed snapshot bearer.
     * Never sends an email parameter; the server deletes only the snapshot's verified account.
     */
    suspend fun deleteAccount(snapshot: String): AccountDeletionOutcome {
        val response = try {
            transport.request("DELETE", "/v1/account", null, snapshot)
        } catch (e: IOException) {
            return AccountDeletionOutcome.NetworkError(e)
        } catch (e: IllegalArgumentException) {
            return AccountDeletionOutcome.InvalidResponse(e.message ?: "Invalid authorization transport configuration")
        }
        return parseAccountDeletionResponse(response.code, response.body)
    }

    private suspend fun safeRequest(method: String, path: String, body: String?, bearer: String?): ApiResult<String> {
        val response = try {
            transport.request(method, path, body, bearer)
        } catch (e: IOException) {
            return ApiResult.NetworkError(e)
        } catch (e: IllegalArgumentException) {
            // The transport rejected its own configuration (e.g. non-HTTPS base URL).
            // Surface it as a result instead of letting it escape into the caller's coroutine.
            return ApiResult.InvalidResponse(e.message ?: "Invalid authorization transport configuration")
        }
        return snapshotFrom(response)
    }

    private fun snapshotFrom(response: TransportResponse): ApiResult<String> {
        if (response.code !in 200..299) {
            val body = response.body?.let { runCatching { JSONObject(it) }.getOrNull() }
            val message = body?.optString("error").orEmpty()
            // Some verdicts carry a machine-readable `code` (e.g. 402 product_mismatch) that
            // callers need to tell a binding mismatch apart from a real purchase refusal.
            val errorCode = body?.optString("code")?.trim()?.takeIf { it.isNotBlank() }
            return ApiResult.HttpError(response.code, message.ifBlank { "HTTP ${response.code}" }, errorCode)
        }
        val raw = response.body ?: return ApiResult.InvalidResponse("Empty response")
        return runCatching { JSONObject(raw).getString("snapshot") }
            .fold(onSuccess = { ApiResult.Success(it) }, onFailure = { ApiResult.InvalidResponse("Missing snapshot") })
    }

    companion object {
        /** Pure response parser for DELETE /v1/account (testable without HTTP). */
        internal fun parseAccountDeletionResponse(code: Int, body: String?): AccountDeletionOutcome {
            val json = body?.takeIf { it.isNotBlank() }?.let { runCatching { JSONObject(it) }.getOrNull() }
            if (code in 200..299) {
                if (json == null) return AccountDeletionOutcome.InvalidResponse("Empty or invalid account-deletion response")
                val ok = json.optBoolean("ok", false)
                val deleted = json.optJSONObject("deleted")
                if (!ok && deleted == null) return AccountDeletionOutcome.InvalidResponse("Account deletion was not confirmed")
                return AccountDeletionOutcome.Deleted(
                    credential = deleted?.optBoolean("credential", false) ?: false,
                    role = deleted?.optBoolean("role", false) ?: false,
                    entitlement = deleted?.optBoolean("entitlement", false) ?: false,
                    rosterMember = deleted?.optBoolean("rosterMember", false) ?: false,
                    bindings = deleted?.optInt("bindings", 0) ?: 0
                )
            }
            val errorText = json?.optString("error").orEmpty()
            val errorCode = json?.optString("code")?.trim()?.takeIf { it.isNotBlank() }
            if (code == 401 && (errorText == "account_deleted" || errorCode == "account_deleted")) {
                return AccountDeletionOutcome.AlreadyDeleted
            }
            val message = json?.optString("message").orEmpty().ifBlank { errorText }.ifBlank { "HTTP $code" }
            return AccountDeletionOutcome.HttpError(code, message, errorCode ?: errorText.takeIf { it.isNotBlank() })
        }
    }
}