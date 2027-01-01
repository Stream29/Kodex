package io.github.stream29.kodex.mcp.impl

import io.github.stream29.kodex.mcp.contract.McpOAuthConfiguration
import io.github.stream29.kodex.mcp.contract.McpServerConfiguration
import io.github.stream29.kodex.mcp.contract.formatMcpDiagnostic
import io.github.stream29.kodex.mcp.contract.mcpCommandDiagnosticSecrets
import io.github.stream29.kodex.mcp.contract.redactMcpDiagnostic
import io.github.stream29.kodex.utils.coroutines.StorageHandoff
import io.ktor.http.encodeURLParameter
import io.modelcontextprotocol.kotlin.sdk.client.StreamableHttpError
import io.modelcontextprotocol.kotlin.sdk.types.McpException

internal fun McpServerConfiguration.diagnosticSecrets(): List<String> = when (this) {
    is McpServerConfiguration.Stdio -> mcpCommandDiagnosticSecrets(command)
    is McpServerConfiguration.StreamableHttp -> (
        headers.values.map { it.value } + listOfNotNull(
            oauth?.client?.clientSecret?.value,
            (oauth as? McpOAuthConfiguration.Initialized)?.accessToken?.value,
            (oauth as? McpOAuthConfiguration.Initialized)?.refreshToken?.value,
        )
    ).withUrlEncodings()
}

internal fun List<String>.withUrlEncodings(): List<String> =
    flatMap { listOf(it, it.encodeURLParameter(), it.encodeURLParameter(spaceToPlus = true)) }

internal fun Throwable.toMcpDiagnostic(knownSecrets: List<String>): String {
    val details = buildList {
        val seen = mutableListOf<Throwable>()
        var current: Throwable? = this@toMcpDiagnostic
        while (current != null && seen.none { it === current }) {
            seen += current
            when (current) {
                is StreamableHttpError -> current.code?.let { add("HTTP $it") }
                is McpException -> {
                    add("JSON-RPC error ${current.code}")
                    current.data?.let { add("JSON-RPC error data: $it") }
                }
            }
            current = current.cause
        }
    }
    return (details + formatMcpDiagnostic(this, knownSecrets))
        .joinToString("\n")
        .let { redactMcpDiagnostic(it, knownSecrets) }
}

/** A boundary exception whose message and chain are safe to publish, including via generic handlers. */
internal class McpDiagnosticException(message: String) : IllegalStateException(message)

internal fun Throwable.asMcpDiagnosticException(phase: String, secrets: List<String>): McpDiagnosticException {
    if (this is StorageHandoff) throw this
    return McpDiagnosticException("$phase: ${toMcpDiagnostic(secrets)}")
}
