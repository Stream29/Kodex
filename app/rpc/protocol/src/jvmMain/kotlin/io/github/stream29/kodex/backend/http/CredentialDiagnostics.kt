package io.github.stream29.kodex.backend.http

import io.ktor.http.HttpStatusCode
import java.sql.SQLException
import java.util.Collections
import java.util.IdentityHashMap

/** A projection, never a wrapper around a credential-bearing throwable. */
public class CredentialDiagnostic internal constructor(message: String) : IllegalStateException(message)

/** [operation] is a local operation name, never a URL, response, query, or exception message. */
public fun credentialFailure(operation: String, failure: Throwable): CredentialDiagnostic {
    val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
    val text = buildString {
        append(operation)
        fun visit(error: Throwable, relation: String, depth: Int) {
            if (!seen.add(error)) return
            append(relation)
            if (depth >= 12 || seen.size >= 32) {
                append("[exception chain truncated]")
                return
            }
            when (error) {
                is CredentialDiagnostic -> append(error.message)
                else -> {
                    append(error.javaClass.simpleName.ifEmpty { error.javaClass.name })
                    if (error is SQLException) {
                        error.sqlState?.takeIf { it.matches(Regex("[A-Z0-9]{5}")) }?.let { append(" SQLSTATE ").append(it) }
                    }
                    if (error is java.net.URISyntaxException && error.index >= 0) append(" at index ").append(error.index)
                    val message = error.message.orEmpty()
                    if (error is java.net.SocketException) {
                        // OS messages may end with an address; retain the known failure, not its payload.
                        socketReasons.firstOrNull { message.contains(it, ignoreCase = true) }?.let { append(": ").append(it) }
                    }
                    if (message.startsWith("MCP OAuth ")) {
                        // MCP's public exception carries the local phase and HTTP status in text,
                        // but may also quote the endpoint, raw descriptions, or unknown credentials.
                        val status = mcpStatus.find(message.take(DiagnosticLimit))?.groupValues?.get(1)?.toIntOrNull()
                        append("; ").append(providerDenial("MCP OAuth", status, message).message)
                    }
                }
            }
            error.cause?.let { visit(it, "; caused by ", depth + 1) }
            if (error is SQLException) error.nextException?.let { visit(it, "; next SQL exception ", depth + 1) }
            for (suppressed in error.suppressed) {
                if (seen.size >= 32) { append("; [suppressed exceptions truncated]"); break }
                visit(suppressed, "; suppressed ", depth + 1)
            }
        }
        visit(failure, ": ", 0)
    }
    return CredentialDiagnostic(text.boundCredentialDiagnostic()).also { it.stackTrace = failure.stackTrace }
}

private const val DiagnosticLimit = 4096
private val socketReasons = listOf("Address already in use", "Connection refused", "Connection reset", "Network is unreachable", "Permission denied", "Broken pipe")
private val mcpStatus = Regex("""\(HTTP ([1-5][0-9]{2})\)""")
private fun String.boundCredentialDiagnostic(): String =
    if (length <= DiagnosticLimit) this else take(DiagnosticLimit - 12) + " [truncated]"

// A provider can return a secret even in error_description, error, or an HTTP reason phrase.
// Recognize protocol meanings; never copy arbitrary matches or surrounding words into the result.
private val denialReasons = listOf(
    "invalid_grant", "invalid_client", "invalid_request", "invalid_scope", "invalid_token",
    "unauthorized_client", "unsupported_grant_type", "unsupported_response_type", "access_denied",
    "authorization_pending", "expired_token", "slow_down", "temporarily_unavailable", "server_error",
    "interaction_required", "login_required", "consent_required", "insufficient_scope",
    "account_deactivated", "account_suspended", "refresh_token_reused", "refresh_token_expired",
    "refresh_token_revoked", "organization_policy", "user_denied", "consent_denied", "upstream_busy",
    "rate_limit_exceeded", "device_code_login_is_not_enabled", "invalid_api_key", "insufficient_quota",
    "session_revoked", "permission_denied", "account_disabled", "blocked_by_policy", "admin_consent_required",
    "user_declined", "consent_declined", "user_cancelled", "user_canceled", "policy_violation",
    "malformed_json", "malformed_bearer_challenge", "expected_a_json_object",
).associateWith { Regex("(?<![a-z0-9_])" + it.replace("_", "[ _-]+") + "(?![a-z0-9_])", RegexOption.IGNORE_CASE) }

public fun providerDenial(operation: String, status: Int?, vararg descriptions: String?): CredentialDiagnostic {
    val text = descriptions.filterNotNull().map { it.take(DiagnosticLimit) }
    return CredentialDiagnostic(buildString {
        append(operation)
        status?.let { append(": HTTP ").append(it).append(' ').append(HttpStatusCode.fromValue(it).description) }
        for ((reason, pattern) in denialReasons) {
            if (text.any(pattern::containsMatchIn)) {
                append("; ").append(reason)
                if ('_' in reason) append(" (").append(reason.replace('_', ' ')).append(')')
            }
        }
        if (descriptions.any { it != null && it.length > DiagnosticLimit }) append(" [provider diagnostic input truncated]")
    })
}

private val credentialValue = Regex(
    """(?im)(\b(?:proxy-authorization|authorization|set-cookie|cookie|kodex_session|x-api-key|api[_-]?key|access[_-]?token|refresh[_-]?token|id[_-]?token|device[_-]?token|client[_-]?token|enrollment[_-]?token|token|client[_-]?secret|code[_-]?verifier|authorization[_-]?code|password)["']?\s*[:=][ \t]*)(?:"(?:\\.|[^"\\])*"?|'(?:\\.|[^'\\])*'?|[^\r\n<>,}&]+)""",
)
private val authScheme = Regex("""(?i)(\b(?:bearer|basic)[ \t]+)[^\s<>"',;\[\]]+""")
private val credentialToken = Regex("""\b(?:sk-(?:proj-)?[A-Za-z0-9_+/-]{16,}={0,2}|eyJ[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+)""")
private val urlUserInfo = Regex("""(?i)([a-z][a-z0-9+.-]*://)[^\s/?#<>]+@""")
private val authUrlQuery = Regex("""(?i)([?&#](?:code|state|session_state|code_challenge|device_auth_id|user_code)=)[^\s&<>"']+""")

/** Secondary guard for diagnostic text; credential-bearing producers must not attach raw payloads. */
public fun String.protectDiagnosticCredentials(): String =
    credentialToken.replace(authScheme.replace(credentialValue.replace(
        authUrlQuery.replace(urlUserInfo.replace(this, "$1[redacted]@"), "$1[redacted]"),
    ) { "${it.groupValues[1]}[redacted]" }, "$1[redacted]"), "[redacted]")
