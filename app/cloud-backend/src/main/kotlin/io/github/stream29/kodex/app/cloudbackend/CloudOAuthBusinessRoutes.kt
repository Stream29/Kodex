package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.app.backend.persistence.McpOAuthRedirectUriResolution
import io.github.stream29.kodex.app.backend.persistence.PostgresMcpServerStore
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
import io.github.stream29.kodex.backend.http.requireWriteOwner
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.TenantRole
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.provider.ProviderOAuth
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes as G
import io.github.stream29.kodex.rpc.models.AttemptRef
import io.github.stream29.kodex.rpc.models.McpOAuthRedirectUri
import io.github.stream29.kodex.rpc.models.OAuthTarget

internal fun CloudBusinessRoutes.registerOAuthDomains(
    oauthAttempts: ProviderOAuth,
    mcpStore: PostgresMcpServerStore,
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
        val caller = identity.user
        val owner = caller.requireWriteOwner(body.scope)
        val target = body.target
        if (target is OAuthTarget.Mcp) mcpStore.requireServer(caller, owner, target.serverName)
        oauthOutcome { oauthAttempts.startAttempt(caller, owner, target) }
    }
    stream(G.observeOAuthAttempt) { p, _ ->
        val user = identity.user
        oauthAttempts.observeAttempt(user, oauthAttempts.attemptOwner(user, p.ref), p.ref)
    }
    unary(G.releasePendingOAuthAttempt) { p, _ ->
        val user = identity.user
        oauthAttempts.releasePending(user, oauthAttempts.attemptOwner(user, p.ref), p.ref)
    }
    unary(G.cancelOAuthAttempt) { p, _ ->
        val user = identity.user
        oauthAttempts.cancelAttempt(user, oauthAttempts.attemptOwner(user, p.ref), p.ref)
    }
}

// Follow-up URLs carry only the opaque reference. The store also checks the initiating user,
// so even a second Owner cannot observe or cancel another Owner's tenant attempt.
internal suspend fun ProviderOAuth.attemptOwner(caller: UserContext, ref: AttemptRef): ResourceOwner {
    val personal = ResourceOwner.User(caller.userId, caller.tenantId)
    if (caller.role != TenantRole.Owner) return personal
    return try {
        readAttempt(caller, personal, ref)
        personal
    } catch (unavailable: BusinessRejected) {
        if (unavailable.code != BusinessErrorCode.OAUTH_RESULT_UNAVAILABLE) throw unavailable
        ResourceOwner.Tenant(caller.tenantId)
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
