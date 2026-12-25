package io.github.stream29.kodex.rpc.browser

import io.github.stream29.kodex.rpc.client.http.BusinessHttpClient
import io.github.stream29.kodex.rpc.contract.http.AuthBusiness
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import kotlinx.coroutines.CoroutineScope

/**
 * Uses the current same-origin browser deployment base URL exported by
 * `globalThis.kodexBrowserAuth.baseUrl` (preserving any reverse-proxy subpath prefix) and
 * browser-managed session cookie, without a bearer token. Each subscription opens its own SSE
 * request in the collecting coroutine. For turn controls, HTTP 202 confirms admission only;
 * execution is observed separately.
 */
public expect suspend fun <R> withCloudBrowserBusinessClient(
    protocolVersion: String,
    block: suspend CoroutineScope.(BusinessHttpClient) -> R,
): R

/**
 * Resolves an encoded root-relative backend target (starting with `/`, not `//`, optional query,
 * no fragment) against the current same-origin browser deployment base URL exported by
 * `globalThis.kodexBrowserAuth.baseUrl`, preserving any reverse-proxy subpath prefix without
 * re-encoding query parameters or falling back to `location.origin`.
 *
 * @throws IllegalStateException if browser location origin or `kodexBrowserAuth.baseUrl` is
 * missing, malformed, has a trailing slash/query/fragment/credentials, or is not same-origin,
 * or if [target] is not a valid root-relative path or escapes the deployment base path.
 */
public expect fun resolveBrowserBackendUrl(target: String): String

public expect fun cloudBrowserAuthClient(protocolVersion: String): AuthBusiness
public expect fun cloudBrowserGlobalClient(protocolVersion: String): GlobalBusiness
