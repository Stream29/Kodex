package io.github.stream29.kodex.rpc.client.http

import io.github.stream29.kodex.rpc.contract.http.BusinessParameters
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes as G
import io.github.stream29.kodex.rpc.models.AttemptRef
import io.github.stream29.kodex.rpc.models.OAuthAttemptStarted
import io.github.stream29.kodex.rpc.models.OAuthAttemptState
import io.github.stream29.kodex.rpc.models.OAuthTarget
import kotlinx.coroutines.flow.Flow

public actual fun httpOAuthAttemptBusiness(client: BusinessHttpClient): OAuthAttemptBusiness =
    HttpOAuthAttemptBusinessAdapter(client)

private class HttpOAuthAttemptBusinessAdapter(
    private val client: BusinessHttpClient,
) : OAuthAttemptBusiness {
    override suspend fun startOAuthAttempt(target: OAuthTarget): OAuthAttemptStarted =
        client.unary(G.startOAuthAttempt, Unit, BusinessRequests.StartOAuth(target))

    override suspend fun getOAuthAttempt(ref: AttemptRef): OAuthAttemptState =
        client.unary(G.getOAuthAttempt, BusinessParameters.Attempt(ref), Unit)

    override fun observeOAuthAttempt(ref: AttemptRef): Flow<OAuthAttemptState> =
        client.oauthAttemptStates(ref)

    override suspend fun releasePendingOAuthAttempt(ref: AttemptRef): Unit =
        client.unary(G.releasePendingOAuthAttempt, BusinessParameters.Attempt(ref), Unit)

    override suspend fun cancelOAuthAttempt(ref: AttemptRef): Unit =
        client.unary(G.cancelOAuthAttempt, BusinessParameters.Attempt(ref), Unit)
}
