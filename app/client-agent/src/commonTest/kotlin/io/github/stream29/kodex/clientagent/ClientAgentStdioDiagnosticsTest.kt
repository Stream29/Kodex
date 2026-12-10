package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentControlFrame
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.StdioMcpSpec
import io.github.stream29.kodex.mcp.contract.McpClientFailureReason
import io.github.stream29.kodex.mcp.contract.McpClientState
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs

class ClientAgentStdioDiagnosticsTest {
    @Test
    fun invalidHostedConfigurationPublishesTheCauseWithoutTheCredential(): Unit = runBlocking {
        val host = ClientAgentStdioMcpHost(this, EnvironmentId("fixture"), userHome = null)
        val states = Channel<EnvironmentControlFrame.McpStdioStatePush>(Channel.UNLIMITED)
        val generation = ConnectionGeneration(1)
        val secret = "fixture-stdio-credential"
        try {
            host.attachSession(generation) { states.send(it) }
            host.apply(EnvironmentControlFrame.McpStdioConfigSync(
                generation, 9, mapOf("broken" to StdioMcpSpec("API_TOKEN='$secret' fixture-mcp\n")),
            ))
            val push = withTimeout(5_000) {
                var next = states.receive()
                while (next.servers.getValue("broken").state !is McpClientState.Failed) next = states.receive()
                next
            }
            val failure = assertIs<McpClientState.Failed>(push.servers.getValue("broken").state)
            assertEquals(McpClientFailureReason.Transport, failure.reason)
            val diagnostic = requireNotNull(failure.diagnostic)
            assertContains(diagnostic, "fixture-mcp")
            assertContains(diagnostic, "IllegalArgumentException")
            assertContains(diagnostic, "must be a single line")
            assertFalse(secret in diagnostic)
        } finally {
            host.releaseConfigurationAndJoin()
        }
    }
}
