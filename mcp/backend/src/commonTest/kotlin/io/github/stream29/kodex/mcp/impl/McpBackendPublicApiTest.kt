package io.github.stream29.kodex.mcp.impl

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.mcp.contract.McpOAuthClient
import io.github.stream29.kodex.mcp.contract.McpOAuthConfiguration
import io.github.stream29.kodex.mcp.contract.McpOAuthPendingContext
import io.github.stream29.kodex.mcp.contract.ResolvedOAuthMetadata
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.test.assertEquals

internal fun pendingContext(oauth: McpOAuthConfiguration.Uninitialized): McpOAuthPendingContext =
    McpOAuthPendingContext(
        "https://oauth.example.test/mcp",
        oauth,
        ResolvedOAuthMetadata(
            "https://issuer.example.test/authorize", "https://issuer.example.test/token",
            emptyList(), null, "https://oauth.example.test/mcp", oauth.scopes,
        ),
        "fixture-verifier",
    )

val mcpBackendPublicApiTest by testSuite {
    test("pending login carries the complete exchange binding across a serialization boundary") {
        val initial = pendingContext(McpOAuthConfiguration.Uninitialized(McpOAuthClient(clientId = "fixture")))
        val restored = Json.decodeFromString<McpOAuthPendingContext>(Json.encodeToString(initial))
        assertEquals(initial.serverUrl, restored.serverUrl)
        assertEquals(initial.oauth, restored.oauth)
        assertEquals(initial.resolvedMetadata, restored.resolvedMetadata)
        assertEquals(initial.verifier, restored.verifier)
    }
}
