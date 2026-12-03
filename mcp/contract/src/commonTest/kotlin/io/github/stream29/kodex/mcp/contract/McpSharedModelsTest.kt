package io.github.stream29.kodex.mcp.contract

import de.infix.testBalloon.framework.core.testSuite
import kotlinx.serialization.json.Json
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

val mcpSharedModelsTest by testSuite {
    val http = McpManagedServerState(
        serverName = "example",
        transport = McpTransportKind.StreamableHttp,
        enabled = true,
        authentication = McpAuthenticationState.NotConfigured,
        connection = McpClientState.Failed(McpClientFailureReason.ConnectionLost),
        toolCount = 1,
        headerNames = listOf("Authorization"),
    )
    val stdio = http.copy(
        transport = McpTransportKind.Stdio,
        connection = McpClientState.Initializing,
        headerNames = emptyList(),
        stdioWorkingDirectory = PlatformPath("""D:\Workspace"""),
        description = "Example description",
        stdioEnvironmentId = "dev",
    )

    test("stdio managed state carries its destination, opaque path, and environment lifecycle") {
        val states = listOf(
            stdio,
            stdio.copy(connection = McpClientState.Failed(McpClientFailureReason.EnvironmentOffline)),
            stdio.copy(connection = McpClientState.Failed(McpClientFailureReason.EnvironmentUnsupported)),
        )
        states.forEach { assertEquals(it, Json.decodeFromString<McpManagedServerState>(Json.encodeToString(it))) }
        assertFailsWith<IllegalArgumentException> { stdio.copy(stdioEnvironmentId = null) }
        assertFailsWith<IllegalArgumentException> { http.copy(stdioEnvironmentId = "dev") }
    }

    test("shared managed state round trips authentication and connection states") {
        val authentications = listOf(
            McpAuthenticationState.NotConfigured,
            McpAuthenticationState.LoginRequired,
            McpAuthenticationState.ReauthorizationRequired,
            McpAuthenticationState.Authorizing,
            McpAuthenticationState.Authorized,
            McpAuthenticationState.Refreshing,
            McpAuthenticationState.Failed("example failure"),
        )
        for (authentication in authentications) {
            val state = http.copy(authentication = authentication)
            assertEquals(state, Json.decodeFromString<McpManagedServerState>(Json.encodeToString(state)))
        }
    }
}
