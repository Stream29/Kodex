package io.github.stream29.kodex.rpc.client.http

import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.models.AttemptRef
import io.github.stream29.kodex.rpc.models.OAuthAttemptStarted
import io.github.stream29.kodex.rpc.models.OAuthAttemptState
import io.github.stream29.kodex.rpc.models.OAuthTarget
import kotlinx.coroutines.flow.Flow

/** The attempt owner is wired separately (FHP-06). No target lookup or legacy attempt IDs. */
public interface OAuthAttemptBusiness {
    public suspend fun startOAuthAttempt(target: OAuthTarget): OAuthAttemptStarted
    public suspend fun getOAuthAttempt(ref: AttemptRef): OAuthAttemptState
    public fun observeOAuthAttempt(ref: AttemptRef): Flow<OAuthAttemptState>
    public suspend fun releasePendingOAuthAttempt(ref: AttemptRef)
    public suspend fun cancelOAuthAttempt(ref: AttemptRef)
}

/** Binds the FHP-04 global routes to a borrowed HTTP client and the independent attempt adapter. */
public expect fun httpGlobalBusiness(client: BusinessHttpClient, oauth: OAuthAttemptBusiness): GlobalBusiness
