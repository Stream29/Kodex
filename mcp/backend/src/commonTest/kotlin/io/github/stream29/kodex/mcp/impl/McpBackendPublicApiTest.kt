package io.github.stream29.kodex.mcp.impl

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.mcp.contract.McpAuthenticationState
import io.github.stream29.kodex.mcp.contract.McpOAuthClient
import io.github.stream29.kodex.mcp.contract.McpOAuthConfiguration
import io.github.stream29.kodex.mcp.contract.McpOAuthPendingContext
import io.github.stream29.kodex.mcp.contract.McpSecret
import io.github.stream29.kodex.mcp.contract.McpServerConfiguration
import io.github.stream29.kodex.mcp.contract.ResolvedOAuthMetadata
import io.github.stream29.kodex.mcp.contract.projectMcpServers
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

    test("projectMcpServers projects Authorizing only for OAuth HTTP servers and restores base state on exit") {
        val uninitializedOAuth = McpOAuthConfiguration.Uninitialized(
            client = McpOAuthClient(redirectUri = "http://127.0.0.1:8080/oauth/mcp/callback"),
        )
        val initializedOAuth = McpOAuthConfiguration.Initialized(
            client = McpOAuthClient(clientId = "cid", redirectUri = "http://127.0.0.1:8080/oauth/mcp/callback"),
            resolvedAuthorizationEndpoint = "https://auth.example.test/authorize",
            resolvedTokenEndpoint = "https://auth.example.test/token",
            accessToken = McpSecret("access-token"),
        )
        val configs = mapOf(
            "a-oauth-uninit" to McpServerConfiguration.StreamableHttp("https://a.example.test/mcp", oauth = uninitializedOAuth),
            "b-oauth-init" to McpServerConfiguration.StreamableHttp("https://b.example.test/mcp", oauth = initializedOAuth),
            "c-plain-http" to McpServerConfiguration.StreamableHttp("https://c.example.test/mcp", oauth = null),
            "d-stdio" to McpServerConfiguration.Stdio(command = "example-mcp", environmentId = "dev"),
            "e-oauth-refreshing" to McpServerConfiguration.StreamableHttp("https://e.example.test/mcp", oauth = initializedOAuth),
            "f-oauth-failed" to McpServerConfiguration.StreamableHttp("https://f.example.test/mcp", oauth = uninitializedOAuth),
        )
        val authStates = mapOf(
            "e-oauth-refreshing" to McpAuthenticationState.Refreshing,
            "f-oauth-failed" to McpAuthenticationState.Failed("previous failure"),
        )

        val baseline = projectMcpServers(configs, emptyMap(), authStates).associate { it.serverName to it.authentication }
        assertEquals(
            mapOf(
                "a-oauth-uninit" to McpAuthenticationState.LoginRequired,
                "b-oauth-init" to McpAuthenticationState.Authorized,
                "c-plain-http" to McpAuthenticationState.NotConfigured,
                "d-stdio" to McpAuthenticationState.NotConfigured,
                "e-oauth-refreshing" to McpAuthenticationState.Refreshing,
                "f-oauth-failed" to McpAuthenticationState.Failed("previous failure"),
            ),
            baseline,
        )

        val authorizing = projectMcpServers(
            configs = configs,
            clients = emptyMap(),
            authStates = authStates,
            authorizingServers = setOf("a-oauth-uninit", "b-oauth-init", "c-plain-http", "d-stdio", "f-oauth-failed", "unknown"),
        ).associate { it.serverName to it.authentication }
        assertEquals(
            mapOf(
                "a-oauth-uninit" to McpAuthenticationState.Authorizing,
                "b-oauth-init" to McpAuthenticationState.Authorizing,
                "c-plain-http" to McpAuthenticationState.NotConfigured,
                "d-stdio" to McpAuthenticationState.NotConfigured,
                "e-oauth-refreshing" to McpAuthenticationState.Refreshing,
                "f-oauth-failed" to McpAuthenticationState.Authorizing,
            ),
            authorizing,
        )

        val afterExit = projectMcpServers(configs, emptyMap(), authStates, authorizingServers = emptySet())
            .associate { it.serverName to it.authentication }
        assertEquals(baseline, afterExit)
    }
}
