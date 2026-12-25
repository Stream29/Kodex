package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.app.backend.persistence.McpOAuthRedirectUriResolution
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessRejected
import io.github.stream29.kodex.backend.http.toBusinessRejected
import io.github.stream29.kodex.provider.catalog.ProviderRejection
import io.github.stream29.kodex.backend.http.CredentialDiagnostic
import io.github.stream29.kodex.backend.http.GlobalOperationRejected
import io.github.stream29.kodex.backend.http.boundDiagnostic
import io.github.stream29.kodex.backend.http.credentialFailure
import io.github.stream29.kodex.backend.http.protectDiagnosticCredentials
import io.github.stream29.kodex.backend.http.rejectBusiness
import io.github.stream29.kodex.provider.ProviderOAuth
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes as G
import io.github.stream29.kodex.rpc.models.McpOAuthRedirectUri

internal fun CloudBusinessRoutes.registerOAuthDomains(
    oauthAttempts: ProviderOAuth,
    resolveMcpRedirectUri: () -> McpOAuthRedirectUriResolution,
) {
    unary(G.getMcpOAuthRedirectUri) { _, _ ->
        when (val resolved = resolveMcpRedirectUri()) {
            is McpOAuthRedirectUriResolution.Ready -> McpOAuthRedirectUri(resolved.uri)
            McpOAuthRedirectUriResolution.NotReady ->
                rejectBusiness(BusinessErrorCode.UNAVAILABLE, "MCP OAuth callback URL is not ready yet.")
            is McpOAuthRedirectUriResolution.Invalid ->
                rejectBusiness(BusinessErrorCode.UNAVAILABLE, resolved.reason)
        }
    }
    unary(G.startOAuthAttempt) { _, body ->
        oauthOutcome { oauthAttempts.startAttempt(body.target) }
    }
    stream(G.observeOAuthAttempt) { p, _ ->
        oauthAttempts.observeAttempt(p.ref)
    }
    unary(G.releasePendingOAuthAttempt) { p, _ ->
        oauthAttempts.releasePending(p.ref)
    }
    unary(G.cancelOAuthAttempt) { p, _ ->
        oauthAttempts.cancelAttempt(p.ref)
    }
}

internal inline fun <T> oauthOutcome(call: () -> T): T = try {
    call()
} catch (failure: IllegalArgumentException) {
    val original = generateSequence(failure) { it.cause as? IllegalArgumentException }.take(32).last()
    val suppressedDiagnostic = original.suppressed.filterIsInstance<CredentialDiagnostic>().firstOrNull()
    val diagnostic = suppressedDiagnostic ?: credentialFailure("Starting OAuth authorization", failure)
    val safeMessage = suppressedDiagnostic?.message
        ?: original.message?.trim()?.takeIf(String::isNotEmpty)?.protectDiagnosticCredentials()?.boundDiagnostic(512)
        ?: diagnostic.message
    when (val classified = original.cause) {
        is ProviderRejection -> {
            if (!classified.globalMarker) throw BusinessRejected(BusinessErrorCode.INVALID_OAUTH_TARGET, message = safeMessage, cause = diagnostic)
            val rejection = classified.toBusinessRejected()
            throw BusinessRejected(rejection.code, rejection.effect, message = safeMessage, cause = diagnostic)
        }
        is GlobalOperationRejected -> throw BusinessRejected(classified.code, classified.effect, message = safeMessage, cause = diagnostic)
        else -> throw BusinessRejected(BusinessErrorCode.INVALID_OAUTH_TARGET, message = safeMessage, cause = diagnostic)
    }
}
