package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.rpc.client.http.BusinessHttpClient
import io.github.stream29.kodex.rpc.client.http.OAuthAttemptBusiness
import io.github.stream29.kodex.rpc.client.http.httpGlobalBusiness
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import kotlinx.coroutines.CoroutineScope

/** The CLI host owns the Native HTTP engine; this only injects typed global calls into the scope. */
internal suspend fun <R> withCloudNativeGlobalBusiness(
    backendUrl: String,
    token: String,
    oauth: (BusinessHttpClient) -> OAuthAttemptBusiness,
    block: suspend CoroutineScope.(GlobalBusiness) -> R,
): R = withCloudNativeBusinessClient(backendUrl, token) { http ->
    block(httpGlobalBusiness(http, oauth(http)))
}
