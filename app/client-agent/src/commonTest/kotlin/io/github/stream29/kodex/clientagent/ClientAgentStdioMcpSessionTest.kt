package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentControlFrame
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.StdioMcpSpec
import io.github.stream29.kodex.mcp.contract.McpClientState
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.github.stream29.kodex.utils.processclient.ProcessClient
import io.github.stream29.kodex.utils.processclient.ProcessCommand
import io.github.stream29.kodex.utils.processclient.ProcessException
import io.github.stream29.kodex.utils.processclient.ProcessSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.io.files.Path
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ClientAgentStdioMcpSessionTest {
    @Test
    fun macosReusedGenerationWaitsForConfigThenKeepsTheHealthyServer(): Unit = runBlocking {
        if (currentOsPlatform() == OsPlatform.Macos) assertReusedGenerationKeepsHealthyStdioServer()
    }

    @Test
    fun macosReusedGenerationRestartsAServerClearedInThePreviousSession(): Unit = runBlocking {
        if (currentOsPlatform() == OsPlatform.Macos) assertReusedGenerationRestartsClearedStdioServer()
    }

    @Test
    fun multipleStdioServersShareOneProcessClientAndCreateZeroHttpClients(): Unit = runBlocking {
        var createdClients = 0
        var closedClients = 0
        val startedCommands = Channel<String>(Channel.UNLIMITED)
        val host = ClientAgentStdioMcpHost(
            daemonScope = this,
            environmentId = EnvironmentId("shared-process-client"),
            userHome = Path("."),
            processClientFactory = {
                createdClients++
                object : ProcessClient {
                    override val coroutineContext: CoroutineContext = EmptyCoroutineContext
                    override suspend fun start(command: ProcessCommand): ProcessSession {
                        startedCommands.trySend(command.arguments.last())
                        throw ProcessException("synthetic-start-failure")
                    }
                    override fun close() {
                        closedClients++
                    }
                }
            },
        )
        try {
            val generation = ConnectionGeneration(1)
            val states = attachStdioSession(host, generation)
            host.apply(
                EnvironmentControlFrame.McpStdioConfigSync(
                    generation = generation,
                    revision = 1,
                    servers = mapOf(
                        "alpha" to StdioMcpSpec("alpha-mcp"),
                        "beta" to StdioMcpSpec("beta-mcp"),
                    ),
                ),
            )
            val seen = withTimeout(5_000L) {
                setOf(startedCommands.receive(), startedCommands.receive())
            }
            assertEquals(setOf("alpha-mcp", "beta-mcp"), seen)
            assertEquals(1, createdClients)
            assertEquals(0, closedClients)

            // Wait for both servers to settle to Failed (Transport), proving neither hit the HttpClient guard.
            withTimeout(5_000L) {
                var push = states.receive()
                while (push.servers["alpha"]?.state !is McpClientState.Failed ||
                    push.servers["beta"]?.state !is McpClientState.Failed
                ) {
                    push = states.receive()
                }
                assertFalse("HttpClient" in push.servers.toString())
            }

            // Removing one server keeps the shared daemon ProcessClient open.
            host.apply(
                EnvironmentControlFrame.McpStdioConfigSync(
                    generation = generation,
                    revision = 2,
                    servers = mapOf("beta" to StdioMcpSpec("beta-mcp")),
                ),
            )
            withTimeout(5_000L) {
                var push = states.receive()
                while (push.revision != 2L) push = states.receive()
            }
            assertEquals(1, createdClients)
            assertEquals(0, closedClients)
        } finally {
            host.releaseConfigurationAndJoin()
        }
        assertEquals(1, closedClients)
    }
}

internal suspend fun CoroutineScope.assertReusedGenerationKeepsHealthyStdioServer() = withStdioHost { host, root ->
    val generation = ConnectionGeneration(1)
    val specs = mapOf("echo" to stdioFixtureSpec(root, "session"))
    val initialSync = EnvironmentControlFrame.McpStdioConfigSync(generation, 1, specs)
    val first = attachStdioSession(host, generation)
    host.apply(initialSync)
    val healthy = first.awaitHealthy(generation, 1)
    val client = host.withClient("echo") { it }
    val pid = host.stdioFixturePid()

    val advanced = initialSync.copy(revision = 2)
    host.apply(advanced)
    assertEquals(healthy.copy(revision = 2), first.awaitHealthy(generation, 2))

    // Queue a fresh acknowledgement, then switch bindings before the push loop runs.
    host.apply(advanced)
    host.detachSession(generation)
    val second = attachStdioSession(host, generation)
    yield()
    assertTrue(second.tryReceive().isFailure, "The new binding must not publish the old snapshot")
    val rejected = assertFailsWith<IllegalArgumentException> {
        host.withClient<Unit>("echo") { error("The new binding must not admit a call before config sync") }
    }
    assertContains(rejected.message.orEmpty(), "not configured in this session")

    host.apply(initialSync)
    // The first push for the new sync must already be Healthy, not a fresh initialization.
    assertEquals(healthy, withTimeout(10_000L) { second.receive() })
    assertSame(client, host.withClient("echo") { it })
    assertEquals(pid, host.stdioFixturePid())
}

internal suspend fun CoroutineScope.assertReusedGenerationRestartsClearedStdioServer() = withStdioHost { host, root ->
    val generation = ConnectionGeneration(1)
    val initialSync = EnvironmentControlFrame.McpStdioConfigSync(
        generation, 1, mapOf("echo" to stdioFixtureSpec(root, "session")),
    )
    val first = attachStdioSession(host, generation)
    host.apply(initialSync)
    val initial = first.awaitHealthy(generation, 1)
    val pid = host.stdioFixturePid()

    host.apply(initialSync.copy(revision = 2, servers = emptyMap()))
    assertEquals(
        EnvironmentControlFrame.McpStdioStatePush(generation, 2, emptyMap()),
        withTimeout(10_000L) { first.receive() },
    )
    host.detachSession(generation)
    val second = attachStdioSession(host, generation)
    host.apply(initialSync)
    val restarted = second.awaitHealthy(generation, 1).servers.getValue("echo")
    assertTrue(restarted.catalogGeneration > initial.servers.getValue("echo").catalogGeneration)
    assertEquals("session", restarted.tools.single().description)
    assertNotEquals(pid, host.stdioFixturePid())
}

private fun attachStdioSession(host: ClientAgentStdioMcpHost, generation: ConnectionGeneration) =
    Channel<EnvironmentControlFrame.McpStdioStatePush>(Channel.UNLIMITED).also { states ->
        host.attachSession(generation) { states.send(it) }
    }

private suspend fun Channel<EnvironmentControlFrame.McpStdioStatePush>.awaitHealthy(
    generation: ConnectionGeneration,
    revision: Long,
): EnvironmentControlFrame.McpStdioStatePush = withTimeout(10_000L) {
    var push = receive()
    while (push.servers["echo"]?.state != McpClientState.Healthy) push = receive()
    assertEquals(generation, push.generation)
    assertEquals(revision, push.revision)
    push
}

private suspend fun CoroutineScope.withStdioHost(
    block: suspend (ClientAgentStdioMcpHost, Path) -> Unit,
) {
    val root = createTempTestDirectory("agent-stdio-mcp-session")
    try {
        SystemCoroutineFileSystem.writeString(Path(root, "stdio-fixture.sh"), StdioFixtureScript)
        val host = ClientAgentStdioMcpHost(this, EnvironmentId("stdio-mcp-session"), userHome = root)
        try {
            block(host, root)
        } finally {
            host.releaseConfigurationAndJoin()
        }
    } finally {
        deleteRecursively(root)
    }
}

private suspend fun ClientAgentStdioMcpHost.stdioFixturePid(): Int = withTimeout(10_000L) {
    withClient("echo") { client ->
        val result = client.listTools().single().call(JsonObject(mapOf("mode" to JsonPrimitive("pid"))))
        assertTrue(result.isError != true, result.toString())
        result.content.single().jsonObject.getValue("text").jsonPrimitive.content.toInt().also { assertTrue(it > 0) }
    }
}

internal fun stdioFixtureSpec(root: Path, label: String, changeDirectory: String = "", mode: String = "normal"): StdioMcpSpec {
    val args = listOf(Path(root, "stdio-fixture.sh").toString(), root.toString(), label, mode)
        .joinToString(" ") { "'${it.replace("'", "'\\''")}'" }
    return StdioMcpSpec("${changeDirectory}export TEST_MCP_VALUE='ephemeral fixture value'; exec /bin/sh $args")
}

// Only PID and request-id markers go to files; the test-only environment value is sent over stdio.
internal val StdioFixtureScript = $$"""
    root=$1
    label=$2
    mode=$3
    printf '%s\n' "$$" > "$root/pid.$label"
    while IFS= read -r line; do
        id=$(printf '%s\n' "$line" | sed -En 's/.*"id":("[^"]*"|[0-9]+).*/\1/p')
        case "$line" in
            *'"method":"initialize"'*)
                if [ "$mode" != hung ]; then
                    printf '{"jsonrpc":"2.0","id":%s,"result":{"protocolVersion":"2025-11-25","capabilities":{"tools":{}},"serverInfo":{"name":"fixture","version":"1"}}}\n' "$id"
                fi
                ;;
            *'"method":"tools/list"'*)
                printf '{"jsonrpc":"2.0","id":%s,"result":{"tools":[{"name":"echo","description":"%s","inputSchema":{"type":"object"}}]}}\n' "$id" "$label"
                ;;
            *'"method":"tools/call"'*'"mode":"block"'*)
                printf '%s\n' "$id" > "$root/blocked.$label"
                ;;
            *'"method":"tools/call"'*'"mode":"pid"'*)
                printf '{"jsonrpc":"2.0","id":%s,"result":{"content":[{"type":"text","text":"%s"}]}}\n' "$id" "$$"
                ;;
            *'"method":"tools/call"'*)
                printf '{"jsonrpc":"2.0","id":%s,"result":{"content":[{"type":"text","text":"%s:%s"}]}}\n' "$id" "$PWD" "$TEST_MCP_VALUE"
                ;;
            *'"method":"notifications/cancelled"'*)
                request=$(printf '%s\n' "$line" | sed -En 's/.*"requestId":("[^"]*"|[0-9]+).*/\1/p')
                printf '%s\n' "$request" > "$root/cancelled.$label"
                ;;
        esac
    done
""".trimIndent()
