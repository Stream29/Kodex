package io.github.stream29.kodex.rpc.browser

import io.github.stream29.kodex.rpc.client.http.BusinessHttpClient
import kotlinx.coroutines.CoroutineScope

/**
 * Uses the current document's origin and browser-managed session cookie, without a bearer token.
 * Subscriptions share a multiplexed SSE connection scoped to [block]. For turn controls,
 * HTTP 202 confirms admission only; execution is observed separately.
 */
public expect suspend fun <R> withCloudBrowserBusinessClient(
    protocolVersion: String,
    block: suspend CoroutineScope.(BusinessHttpClient) -> R,
): R
