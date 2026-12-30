@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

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

/**
 * Copies [count] bytes starting at view-relative [sourceOffset] from [source] into the half-open
 * range `[destinationOffset, destinationOffset + count)` of [destination], preserving byte order.
 *
 * [source] must be a valid `Uint8Array` view from the current JS realm whose `byteLength` fits in
 * a non-negative `Int`. Offsets are relative to the [source] view rather than its underlying
 * `ArrayBuffer`, and no reference to [source] or [destination] is retained. Other bytes in
 * [destination] remain untouched. When [count] is `0`, arguments are still validated without
 * reading elements from [source] or writing to [destination].
 *
 * @throws IllegalArgumentException before any write to [destination] if [source] is not a
 * current-realm `Uint8Array`, its length is invalid or exceeds `Int.MAX_VALUE`, [count] is
 * negative, or either offset is outside `0..(length - count)`.
 */
public expect fun copyBrowserBytes(
    source: kotlin.js.JsAny,
    sourceOffset: Int,
    destination: ByteArray,
    destinationOffset: Int,
    count: Int,
): Unit
