package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentCallOutcome
import io.github.stream29.kodex.env.protocol.EnvironmentControlFrame
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult
import io.github.stream29.kodex.env.protocol.ExecutionCallId
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.StdioMcpSpec
import io.github.stream29.kodex.mcp.contract.McpClientState
import io.github.stream29.kodex.mcp.contract.McpSecret
import io.github.stream29.kodex.mcp.contract.PlatformPath
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.Path
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class ClientAgentStdioMcpHostTest {
    @Test
    fun stdioPathsResolveOnTheTargetWithHomeAsTheDotDefault(): Unit = runBlocking {
        val root = createTempTestDirectory("mcp-paths")
        try {
            val home = Path(root, "home")
            val workspace = Path(root, "workspace")
            val homeChild = Path(home, "child")
            val workspaceChild = Path(workspace, "child")
            SystemCoroutineFileSystem.createDirectories(homeChild)
            SystemCoroutineFileSystem.createDirectories(workspaceChild)
            val resolver = ClientAgentPathResolver(
                osPlatform = currentOsPlatform(),
                fileSystem = SystemCoroutineFileSystem,
                userHomeOverride = home,
                defaultWorkingDirectory = workspace,
            )
            for (input in listOf(".", "", " \t", "~")) {
                assertEquals(PlatformPath(home.toString()), resolver.resolveMcpWorkingDirectory(PlatformPath(input)))
            }
            for (input in listOf("~/child", "~\\child", homeChild.toString())) {
                assertEquals(PlatformPath(homeChild.toString()), resolver.resolveMcpWorkingDirectory(PlatformPath(input)))
            }
            assertEquals(PlatformPath(workspaceChild.toString()), resolver.resolveMcpWorkingDirectory(PlatformPath("child")))
        } finally {
            deleteRecursively(root)
        }
    }

    @Test
    fun currentRevisionsPublishTheirOwnCatalogAndRetireChangedOrRemovedServers(): Unit = runBlocking {
        if (currentOsPlatform() != OsPlatform.Linux) return@runBlocking
        withFixture {
            val first = backend.awaitConnection(env)
            assertTrue(first.hello.capabilities.mcpStdio)
            val original = spec("original")
            sync(first.generation, 5, mapOf("echo" to original, "slow" to spec("slow", mode = "hung")))
            val initial = healthy(first.generation, 5)
            assertEquals(McpClientState.Connecting, initial.servers.getValue("slow").state)
            assertEquals("original", initial.servers.getValue("echo").tools.single().description)
            val originalPid = marker("pid.original")
            val slowPid = marker("pid.slow")

            sync(ConnectionGeneration(first.generation.value + 1), 99, mapOf("echo" to spec("wrong-generation")))
            sync(first.generation, 4, mapOf("echo" to spec("old-revision")))
            sync(first.generation, 6, mapOf("echo" to original))
            val retained = healthy(first.generation, 6).servers.getValue("echo")
            assertEquals(initial.servers.getValue("echo").catalogGeneration, retained.catalogGeneration)
            assertEquals(originalPid, marker("pid.original"))
            assertGone(slowPid)
            assertFalse(SystemCoroutineFileSystem.exists(Path(root, "pid.wrong-generation")))
            assertFalse(SystemCoroutineFileSystem.exists(Path(root, "pid.old-revision")))

            val unknown = assertIs<EnvironmentCallOutcome.ToolError>(
                dispatch("unknown", EnvironmentOperation.McpCallTool("echo", "not-a-tool", JsonObject(emptyMap()))),
            )
            assertContains(unknown.message, "has no tool")
            val reconnect = dispatch("reconnect", EnvironmentOperation.McpReconnect("echo"))
            assertEquals(EnvironmentOperationResult.McpReconnectOutput, assertIs<EnvironmentCallOutcome.Succeeded>(reconnect).result)
            val reconnected = healthy(first.generation, 6, afterCatalog = retained.catalogGeneration)
            assertGone(originalPid)
            val reconnectedPid = marker("pid.original")
            assertNotEquals(originalPid, reconnectedPid)

            // Equal revisions are allowed; a different spec still needs a fresh client and catalog.
            sync(first.generation, 6, mapOf("echo" to spec("replacement", PlatformPath("~/child"))))
            val replacement = healthy(first.generation, 6, afterCatalog = reconnected.servers.getValue("echo").catalogGeneration)
            assertEquals("replacement", replacement.servers.getValue("echo").tools.single().description)
            assertGone(reconnectedPid)
            val result = assertIs<EnvironmentCallOutcome.Succeeded>(dispatch("call", toolCall())).result
            val content = assertIs<EnvironmentOperationResult.McpCallToolOutput>(result).result.content.single()
            assertEquals("${Path(root, "home", "child")}:ephemeral-fixture-value", content.jsonObject["text"]!!.jsonPrimitive.content)
            assertFalse(replacement.toString().contains("ephemeral-fixture-value"))

            val replacementPid = marker("pid.replacement")
            sync(first.generation, 7, emptyMap())
            backend.awaitMcpState(env) { it.generation == first.generation && it.revision == 7L && it.servers.isEmpty() }
            assertGone(replacementPid)
            val missing = assertIs<EnvironmentCallOutcome.ToolError>(dispatch("removed", toolCall()))
            assertContains(missing.message, "not configured")
        }
    }

    @Test
    fun cancelCallReachesTheMcpPeerAndSessionExitReapsProcesses(): Unit = runBlocking {
        if (currentOsPlatform() != OsPlatform.Linux) return@runBlocking
        withFixture {
            val first = backend.awaitConnection(env)
            sync(first.generation, 20, mapOf("echo" to spec("first"), "slow" to spec("nonhealthy", mode = "hung")))
            healthy(first.generation, 20)
            val firstPid = marker("pid.first")
            val slowPid = marker("pid.nonhealthy")
            val connecting = assertIs<EnvironmentCallOutcome.ToolError>(
                dispatch("connecting", EnvironmentOperation.McpCallTool("slow", "echo", JsonObject(emptyMap()))),
            )
            assertContains(connecting.message, "Connecting")

            val blocked = ExecutionCallId("blocked")
            backend.dispatch(env, blocked, toolCall("block"))
            val requestId = marker("blocked.first")
            backend.cancelCall(env, blocked, "test cancel")
            assertEquals(EnvironmentCallOutcome.Cancelled("test cancel"), backend.awaitResult(blocked).outcome)
            assertEquals(requestId, marker("cancelled.first"))
            assertIs<EnvironmentCallOutcome.Succeeded>(dispatch("after-cancel", toolCall()))

            // Disconnect with another request still running and with another server still initializing.
            SystemCoroutineFileSystem.delete(Path(root, "blocked.first"))
            backend.dispatch(env, ExecutionCallId("disconnect"), toolCall("block"))
            marker("blocked.first")
            backend.forceDropConnection(env)
            val second = backend.awaitConnection(env, ConnectionGeneration(2))
            assertGone(firstPid)
            assertGone(slowPid)
            assertIs<EnvironmentCallOutcome.ToolError>(dispatch("no-replay", toolCall()))
            sync(second.generation, 1, mapOf("echo" to spec("second")))
            healthy(second.generation, 1)
            val secondPid = marker("pid.second")

            backend.sendFrame(env, EnvironmentControlFrame.AgentDraining(first.generation))
            assertIs<EnvironmentCallOutcome.Succeeded>(dispatch("stale-drain", toolCall()))
            backend.sendFrame(env, EnvironmentControlFrame.AgentDraining(second.generation))
            val third = backend.awaitConnection(env, ConnectionGeneration(3))
            assertGone(secondPid)

            sync(third.generation, 1, mapOf("echo" to spec("third")))
            healthy(third.generation, 1)
            val thirdPid = marker("pid.third")
            daemon.shutdown("mcp shutdown test")
            assertEquals(third.generation, backend.awaitDraining(env).generation)
            assertGone(thirdPid)
        }
    }
}

private suspend fun CoroutineScope.withFixture(block: suspend McpFixture.() -> Unit) {
    val root = createTempTestDirectory("agent-stdio-mcp")
    val backend = MockBackendWsServer()
    try {
        val home = Path(root, "home")
        SystemCoroutineFileSystem.createDirectories(Path(home, "child"))
        SystemCoroutineFileSystem.writeString(Path(root, "stdio-fixture.sh"), StdioFixtureScript)
        val env = EnvironmentId("stdio-mcp-test")
        val executor = DefaultClientAgentExecutor(userHomeOverride = home, defaultWorkingDirectory = root)
        try {
            val daemon = ClientAgentDaemon(
                config = ClientAgentConfig(
                    backendUrl = backend.start(),
                    token = "test-daemon-token",
                    environmentId = env,
                    displayName = "Test stdio host",
                    allowInsecureLoopback = true,
                    reconnectDelayMillis = 30,
                ),
                executor = executor,
            )
            daemon.start()
            try {
                McpFixture(root, env, backend, daemon).block()
            } finally {
                daemon.shutdown()
            }
        } finally {
            executor.close()
        }
    } finally {
        backend.close()
        deleteRecursively(root)
    }
}

private class McpFixture(
    val root: Path,
    val env: EnvironmentId,
    val backend: MockBackendWsServer,
    val daemon: ClientAgentDaemon,
) {
    fun spec(label: String, path: PlatformPath = PlatformPath("."), mode: String = "normal") = StdioMcpSpec(
        command = "/bin/sh",
        args = listOf(Path(root, "stdio-fixture.sh").toString(), root.toString(), label, mode),
        environment = mapOf("TEST_MCP_VALUE" to McpSecret("ephemeral-fixture-value")),
        workingDirectory = path,
    )

    suspend fun sync(generation: ConnectionGeneration, revision: Long, specs: Map<String, StdioMcpSpec>) {
        backend.sendFrame(env, EnvironmentControlFrame.McpStdioConfigSync(generation, revision, specs))
    }

    suspend fun healthy(generation: ConnectionGeneration, revision: Long, afterCatalog: Long = 0) =
        backend.awaitMcpState(env) { push ->
            val echo = push.servers["echo"]
            push.generation == generation && push.revision == revision &&
                echo?.state == McpClientState.Healthy && echo.catalogGeneration > afterCatalog
        }

    fun toolCall(mode: String = "echo") =
        EnvironmentOperation.McpCallTool("echo", "echo", JsonObject(mapOf("mode" to JsonPrimitive(mode))))

    suspend fun dispatch(id: String, operation: EnvironmentOperation): EnvironmentCallOutcome {
        val callId = ExecutionCallId(id)
        backend.dispatch(env, callId, operation)
        return backend.awaitResult(callId).outcome
    }

    suspend fun marker(name: String): String = withTimeout(5_000L) {
        val path = Path(root, name)
        var value = ""
        while (value.isEmpty()) {
            if (SystemCoroutineFileSystem.exists(path)) value = SystemCoroutineFileSystem.readString(path).trim()
            if (value.isEmpty()) delay(10)
        }
        value
    }

    // Assert the actual direct child exited and was reaped, not only that a state frame was sent.
    suspend fun assertGone(pid: String) = withTimeout(5_000L) {
        assertTrue(pid.toInt() > 0)
        while (SystemCoroutineFileSystem.exists(Path("/proc", pid))) delay(10)
    }
}

// Only PID and request-id markers go to files; the test-only environment value is sent over stdio.
private val StdioFixtureScript = $$"""
    root=$1
    label=$2
    mode=$3
    printf '%s\n' "$$" > "$root/pid.$label"
    while IFS= read -r line; do
        id=$(printf '%s\n' "$line" | sed -n 's/.*"id":\("[^"]*"\|[0-9][0-9]*\).*/\1/p')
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
            *'"method":"tools/call"'*)
                printf '{"jsonrpc":"2.0","id":%s,"result":{"content":[{"type":"text","text":"%s:%s"}]}}\n' "$id" "$PWD" "$TEST_MCP_VALUE"
                ;;
            *'"method":"notifications/cancelled"'*)
                request=$(printf '%s\n' "$line" | sed -n 's/.*"requestId":\("[^"]*"\|[0-9][0-9]*\).*/\1/p')
                printf '%s\n' "$request" > "$root/cancelled.$label"
                ;;
        esac
    done
""".trimIndent()
