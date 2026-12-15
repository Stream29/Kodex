package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes as G
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.rpc.server.GlobalOperationRejected
import io.github.stream29.kodex.rpc.server.CredentialDiagnostic
import io.github.stream29.kodex.rpc.server.credentialFailure

internal fun CloudBusinessRoutes.registerOAuthDomains(oauthAttempts: PostgresOAuthAttemptStore) {
    unary(G.startOAuthAttempt) { _, body ->
        oauthOutcome { oauthAttempts.start(body.target) }
    }
    unary(G.getOAuthAttempt) { p, _ ->
        oauthAttempts.read(p.ref)
    }
    stream(G.observeOAuthAttempt) { p, _ ->
        oauthAttempts.observe(p.ref)
    }
    unary(G.releasePendingOAuthAttempt) { p, _ ->
        oauthAttempts.cancel(p.ref, pendingOnly = true)
    }
    unary(G.cancelOAuthAttempt) { p, _ ->
        oauthAttempts.cancel(p.ref)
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
