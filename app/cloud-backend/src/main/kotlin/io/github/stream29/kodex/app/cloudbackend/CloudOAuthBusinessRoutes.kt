package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.backend.http.CredentialDiagnostic
import io.github.stream29.kodex.backend.http.GlobalOperationRejected
import io.github.stream29.kodex.backend.http.credentialFailure
import io.github.stream29.kodex.provider.ProviderOAuth

import io.github.stream29.kodex.backend.http.BusinessRejected
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes as G
import io.github.stream29.kodex.backend.http.BusinessErrorCode

internal fun CloudBusinessRoutes.registerOAuthDomains(oauthAttempts: ProviderOAuth) {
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
    val diagnostic = original.suppressed.filterIsInstance<CredentialDiagnostic>().firstOrNull()
        ?: credentialFailure("Starting OAuth authorization", failure)
    when (val classified = original.cause) {
        is GlobalOperationRejected -> throw BusinessRejected(classified.code, classified.effect, message = diagnostic.message, cause = diagnostic)
        else -> throw BusinessRejected(BusinessErrorCode.INVALID_OAUTH_TARGET, message = diagnostic.message, cause = diagnostic)
    }
}
