package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes as G
import io.github.stream29.kodex.rpc.server.BackendServices
import io.github.stream29.kodex.rpc.server.GlobalOperationRejected
import io.github.stream29.kodex.rpc.server.CredentialDiagnostic
import io.github.stream29.kodex.rpc.server.credentialFailure

/**
 * Registers the 5 FHP-06 OAuth attempt routes (`G25`, `G27`, `OA-GET`, `OA-SSE`, `OA-REL`)
 * backed by the single-instance [BackendServices.oauthAttempts] owner and [RedisOAuthAttemptStore].
 */
internal fun CloudBusinessRoutes.registerOAuthDomains(
    services: BackendServices,
    oauthAttempts: RedisOAuthAttemptStore,
) {
    val owner = services.oauthAttempts
    owner.attachProjectionSink(oauthAttempts)

    unary(G.startOAuthAttempt) { _, body ->
        oauthOutcome { owner.start(body.target, oauthAttempts) }
    }
    unary(G.getOAuthAttempt) { p, _ ->
        oauthAttempts.read(p.ref, owner)
    }
    stream(G.observeOAuthAttempt) { p, _ ->
        oauthAttempts.observe(p.ref, owner)
    }
    unary(G.releasePendingOAuthAttempt) { p, _ ->
        owner.releasePending(p.ref, oauthAttempts)
    }
    unary(G.cancelOAuthAttempt) { p, _ ->
        owner.cancel(p.ref, oauthAttempts)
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
        else -> throw diagnostic
    }
}
