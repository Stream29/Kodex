package io.github.stream29.kodex.rpc.client.http

import io.github.stream29.kodex.rpc.contract.http.AuthBusiness
import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import kotlinx.coroutines.CoroutineScope

/**
 * Native host entry. [createClient] must return an exclusively owned [HttpClient] that manages
 * its own dedicated engine (`manageEngine = true` with no active `config {}` shared views) for
 * each invocation and honors the supplied configuration (use the existing platform factory).
 * Never supply a pooled client, borrowed engine, `config {}` view, auth, request retries or
 * logging. [baseUrl] is the normalized backend endpoint, without secrets. The client and all
 * uses belong to [block]; no connection or global availability is exposed.
 */
public expect suspend fun <R> withBearerBusinessHttpClient(
    baseUrl: String,
    token: String,
    protocolVersion: String,
    createClient: (HttpClientConfig<*>.() -> Unit) -> HttpClient,
    allowInsecureLoopback: Boolean = false,
    block: suspend CoroutineScope.(BusinessHttpClient) -> R,
): R

/** Login, enrollment and invitation redemption without a bearer. Same engine ownership as [withBearerBusinessHttpClient]. */
public expect suspend fun <R> withAnonymousAuthClient(
    baseUrl: String,
    protocolVersion: String,
    createClient: (HttpClientConfig<*>.() -> Unit) -> HttpClient,
    allowInsecureLoopback: Boolean = false,
    block: suspend CoroutineScope.(AuthBusiness) -> R,
): R
