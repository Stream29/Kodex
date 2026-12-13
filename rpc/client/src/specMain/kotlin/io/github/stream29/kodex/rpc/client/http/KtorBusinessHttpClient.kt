package io.github.stream29.kodex.rpc.client.http

import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import kotlinx.coroutines.CoroutineScope

/**
 * Native host entry. [createClient] must create a dedicated engine for each invocation and honor
 * the supplied configuration (use the existing platform factory). Never supply a pooled client,
 * auth, request retries or logging. [baseUrl] is the normalized backend endpoint, without secrets.
 * The client and all uses belong to [block]; no connection or global availability is exposed.
 */
public expect suspend fun <R> withBearerBusinessHttpClient(
    baseUrl: String,
    token: String,
    protocolVersion: String,
    createClient: (HttpClientConfig<*>.() -> Unit) -> HttpClient,
    multiplexSubscriptions: Boolean = false,
    block: suspend CoroutineScope.(BusinessHttpClient) -> R,
): R
