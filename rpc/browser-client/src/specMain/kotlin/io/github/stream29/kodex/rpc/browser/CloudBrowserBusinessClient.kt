package io.github.stream29.kodex.rpc.browser

import io.github.stream29.kodex.rpc.client.http.BusinessHttpClient
import kotlinx.coroutines.CoroutineScope

/**
 * Uses only the current document's origin and browser-managed session Cookie, no bearer.
 * Until the no-replay gate is resolved, commands fail locally before sending: Chromium can
 * silently retransmit a buffered POST when the server closes a reused HTTP/1.1 connection.
 */
public expect suspend fun <R> withCloudBrowserBusinessClient(
    block: suspend CoroutineScope.(BusinessHttpClient) -> R,
): R
