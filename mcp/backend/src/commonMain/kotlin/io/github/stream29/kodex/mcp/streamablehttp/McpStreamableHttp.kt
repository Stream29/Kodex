package io.github.stream29.kodex.mcp.streamablehttp

import io.github.stream29.kodex.mcp.contract.McpServerConfiguration
import io.github.stream29.kodex.utils.ktorclientext.createPlatformHttpClient
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpSend
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.plugin
import io.ktor.client.plugins.sse.SSE
import io.ktor.client.request.header
import io.ktor.client.request.headers
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.modelcontextprotocol.kotlin.sdk.client.StreamableHttpClientTransport
import io.modelcontextprotocol.kotlin.sdk.shared.Transport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel

/**
 * Creates one MCP Streamable HTTP client owned by this scope.
 *
 * The returned value is an ordinary Ktor [HttpClient]. Completing or cancelling
 * the owning scope closes the client and cancels any in-flight requests.
 *
 * @throws IllegalArgumentException when the owning scope has no Job.
 */
internal fun CoroutineScope.McpStreamableHttpClient(): HttpClient {
    val ownerJob = requireNotNull(coroutineContext[Job]) {
        "McpStreamableHttpClient requires an owning CoroutineScope with a Job."
    }
    return createPlatformHttpClient {
        install(HttpTimeout) {
            connectTimeoutMillis = 15_000
            socketTimeoutMillis = 600_000
        }
        install(SSE)
    }.also { client ->
        ownerJob.invokeOnCompletion { cause ->
            if (cause != null) {
                client.cancel(
                    cause as? CancellationException
                        ?: CancellationException("MCP HTTP client scope cancelled.", cause),
                )
            }
            client.close()
        }
    }
}

/**
 * Creates a server-isolated client view with dynamic bearer authorization.
 *
 * The first callback may refresh an expiring token. A 401 requests one forced
 * refresh and retries only when a token is available. Each returned client has
 * its own interceptor, so credentials cannot be selected by URL or leak across
 * same-endpoint server declarations.
 */
internal fun HttpClient.withMcpAuthorization(
    authorize: suspend (rejectedToken: String?) -> String?,
): HttpClient =
    config {}.also { client ->
        client.plugin(HttpSend).intercept { request ->
            val sentToken = authorize(null)
            sentToken?.let { token ->
                request.headers.remove(HttpHeaders.Authorization)
                request.header(HttpHeaders.Authorization, "Bearer $token")
            }
            val response = execute(request)
            if (response.response.status != HttpStatusCode.Unauthorized || sentToken == null) {
                return@intercept response
            }
            val refreshed = authorize(sentToken) ?: return@intercept response
            response.response.bodyAsChannel().cancel(
                CancellationException("Retrying MCP request after authorization refresh."),
            )
            request.headers.remove(HttpHeaders.Authorization)
            request.header(HttpHeaders.Authorization, "Bearer $refreshed")
            execute(request)
        }
    }

/**
 * Creates an MCP transport using this client's engine and connection pool.
 * Configuration headers are applied to requests; authorization uses the isolated
 * view created by [withMcpAuthorization]. Closing the transport does not close
 * the borrowed client: its scope/connection owner releases that client.
 */
internal fun HttpClient.openMcpStreamableHttpTransport(
    configuration: McpServerConfiguration.StreamableHttp,
): Transport = StreamableHttpClientTransport(
    client = this,
    url = configuration.url,
) {
    headers {
        configuration.headers.forEach { (header, value) -> set(header, value.value) }
    }
}
