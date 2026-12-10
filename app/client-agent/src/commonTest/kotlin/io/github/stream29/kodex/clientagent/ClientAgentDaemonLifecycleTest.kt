package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.env.protocol.BackendInstanceId
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentCallOutcome
import io.github.stream29.kodex.env.protocol.EnvironmentCapabilities
import io.github.stream29.kodex.env.protocol.EnvironmentControlFrame
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult
import io.github.stream29.kodex.env.protocol.ExecutionCallId
import io.github.stream29.kodex.env.protocol.HandshakeErrorCode
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.ktor.websocket.CloseReason
import io.ktor.websocket.close
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.Path
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ClientAgentDaemonLifecycleTest {

    @Test
    fun malformedControlFrameReportsTypeAndFieldWithoutCommandCredentials() {
        val secret = "private-fixture-password"
        val failure = assertFailsWith<IllegalStateException> {
            decodeDaemonControlFrame(
                """{"frame_type":"mcp_stdio_config_sync","generation":1,"servers":{"test":{"command":"PASSWORD=$secret tool"}}}""",
            )
        }
        val diagnostic = failure.stackTraceToString()
        assertTrue("mcp_stdio_config_sync" in diagnostic, diagnostic)
        assertTrue("revision" in diagnostic, diagnostic)
        assertNotNull(failure.cause)
        assertFalse(secret in diagnostic)
    }

    @Test
    fun reconnectReasonPreservesPeerCloseStatusAndRedactsToken(): Unit = runBlocking {
        MockBackendWsServer().use { server ->
            val envId = EnvironmentId("env-peer-close")
            val token = "test-daemon-token"
            val daemon = ClientAgentDaemon(
                ClientAgentConfig(
                    backendUrl = server.start(),
                    token = token,
                    environmentId = envId,
                    displayName = "Peer close",
                    allowInsecureLoopback = true,
                    reconnectDelayMillis = 30_000L,
                ),
            )
            try {
                daemon.start()
                val session = server.awaitConnection(envId).session
                session.close(CloseReason(CloseReason.Codes.INTERNAL_ERROR, "peer storage unavailable (Bearer $token)"))
                val state = withTimeout(5_000L) { daemon.state.first { it is ClientAgentSessionState.Reconnecting } }
                val reason = assertIs<ClientAgentSessionState.Reconnecting>(state).reason
                assertTrue("1011" in reason, reason)
                assertTrue("peer storage unavailable" in reason, reason)
                assertFalse(token in reason)
            } finally {
                daemon.shutdown("test-finished")
            }
        }
    }

    @Test
    fun handshakeHeartbeatAndGracefulDrainingWorkOverLiveWebSocket(): Unit = runBlocking {
        val backendId = BackendInstanceId("backend-live-01")
        val envId = EnvironmentId("env-lifecycle-01")
        val token = "agent-secret-token-live-01"
        val server = MockBackendWsServer(
            backendInstanceId = backendId,
            heartbeatIntervalMillis = 80L,
            deadTimeoutMillis = 10_000L,
        )
        try {
            val baseUrl = server.start()
            val config = ClientAgentConfig(
                backendUrl = baseUrl,
                token = token,
                environmentId = envId,
                displayName = "Linux Dev Box",
                expectedBackendInstanceId = backendId,
                allowInsecureLoopback = true,
                reconnectDelayMillis = 100L,
            )
            val daemon = ClientAgentDaemon(config)
            daemon.start()

            val connectedSnapshot = server.awaitConnection(envId, ConnectionGeneration(1L))
            assertEquals("Bearer $token", connectedSnapshot.authorizationHeader)
            assertEquals(envId, connectedSnapshot.hello.environmentId)
            assertEquals("Linux Dev Box", connectedSnapshot.hello.displayName)
            assertEquals(backendId, connectedSnapshot.hello.expectedBackendInstanceId)

            val state = withTimeout(5_000L) {
                daemon.state.first { it is ClientAgentSessionState.Connected }
            }
            assertEquals(ClientAgentSessionState.Connected(backendId, ConnectionGeneration(1L)), state)

            val heartbeat = server.awaitHeartbeat(envId)
            assertEquals(ConnectionGeneration(1L), heartbeat.generation)
            assertTrue(heartbeat.timestampEpochMillis > 0L)

            daemon.shutdown("graceful-test")
            val draining = server.awaitDraining(envId)
            assertEquals(ConnectionGeneration(1L), draining.generation)
            assertEquals("graceful-test", draining.reason)
            assertEquals(ClientAgentSessionState.Closed, daemon.state.value)
        } finally {
            server.close()
        }
    }

    @Test
    fun handshakeRejectionsAreTerminalWithZeroReconnectLoop() = runBlocking {
        val terminalCodes = listOf(
            HandshakeErrorCode.BACKEND_INSTANCE_MISMATCH,
            HandshakeErrorCode.UNAUTHORIZED,
            HandshakeErrorCode.ROLE_FORBIDDEN,
            HandshakeErrorCode.ENVIRONMENT_REVOKED,
        )

        for (code in terminalCodes) {
            val envId = EnvironmentId("env-reject-${code.name.lowercase()}")
            val server = MockBackendWsServer(
                handshakeDecider = { _, _ -> code },
            )
            try {
                val baseUrl = server.start()
                val daemon = ClientAgentDaemon(
                    ClientAgentConfig(
                        backendUrl = baseUrl,
                        token = "token-for-$code",
                        environmentId = envId,
                        displayName = "Rejected Host",
                        allowInsecureLoopback = true,
                        reconnectDelayMillis = 50L,
                    ),
                )
                daemon.start()

                val rejected = withTimeout(5_000L) {
                    daemon.state.first { it is ClientAgentSessionState.Rejected }
                }
                val rejectedState = assertIs<ClientAgentSessionState.Rejected>(rejected)
                assertEquals(code, rejectedState.code)

                // Wait well beyond reconnectDelayMillis and confirm zero reconnect loop.
                delay(250L)
                assertEquals(1, server.connectionAttempts(envId), "Expected zero reconnect attempts for $code")
                daemon.shutdown()
            } finally {
                server.close()
            }
        }
    }

    @Test
    fun lifecycleCallDeduplicatorRejectsDuplicateOnSameGenerationAndAcceptsAfterReconnect() = runBlocking {
        val envId = EnvironmentId("env-dedup-01")
        val server = MockBackendWsServer(heartbeatIntervalMillis = 500L)
        var executionCount = 0

        val countingExecutor = object : ClientAgentExecutor {
            override suspend fun execute(
                callId: ExecutionCallId,
                agentId: AgentId?,
                operation: EnvironmentOperation,
                injectedEnv: Map<String, String>,
            ): EnvironmentOperationResult {
                executionCount += 1
                return EnvironmentOperationResult.ShellOutput(
                    sessionId = null,
                    registrationNonce = null,
                    output = "exec-$executionCount",
                    exitCode = 0,
                    running = false,
                )
            }

            override suspend fun cancelCall(callId: ExecutionCallId) = Unit
            override suspend fun cleanupDisconnected() = Unit
            override val terminalOutputPushes: Flow<EnvironmentControlFrame.TerminalOutputPush> = emptyFlow()
            override val terminalExitPushes: Flow<EnvironmentControlFrame.TerminalExitedPush> = emptyFlow()
            override fun close() = Unit
        }

        try {
            val baseUrl = server.start()
            val daemon = ClientAgentDaemon(
                config = ClientAgentConfig(
                    backendUrl = baseUrl,
                    token = "dedup-token",
                    environmentId = envId,
                    displayName = "Dedup Node",
                    allowInsecureLoopback = true,
                    reconnectDelayMillis = 80L,
                ),
                executor = countingExecutor,
            )
            daemon.start()

            try {
                server.awaitConnection(envId, ConnectionGeneration(1L))
                val callId = ExecutionCallId("call-dup-1")
                val op = EnvironmentOperation.ExecCommand(command = "echo once", workingDirectory = "/tmp")

                // First execution on gen 1 succeeds.
                server.dispatch(envId, callId, op)
                val first = server.awaitResult(callId)
                assertEquals(ConnectionGeneration(1L), first.generation)
                val firstSuccess = assertIs<EnvironmentCallOutcome.Succeeded>(first.outcome)
                assertEquals("exec-1", assertIs<EnvironmentOperationResult.ShellOutput>(firstSuccess.result).output)
                assertEquals(1, executionCount)

                // Duplicate callId on same gen 1 is immediately rejected without re-executing!
                val duplicateDeferred = server.sendDuplicateDispatch(envId, callId, op, ConnectionGeneration(1L))
                val duplicate = withTimeout(5_000L) { duplicateDeferred.await() }
                assertEquals(ConnectionGeneration(1L), duplicate.generation)
                assertIs<EnvironmentCallOutcome.DuplicateRejected>(duplicate.outcome)
                assertEquals(1, executionCount, "Duplicate callId on same generation must not re-execute")

                // Force disconnect -> daemon reconnects and receives generation 2.
                server.forceDropConnection(envId)
                server.awaitConnection(envId, ConnectionGeneration(2L))

                // Same callId on new generation 2 is accepted cleanly!
                server.dispatch(envId, callId, op)
                val afterReconnect = server.awaitResult(callId)
                assertEquals(ConnectionGeneration(2L), afterReconnect.generation)
                val secondSuccess = assertIs<EnvironmentCallOutcome.Succeeded>(afterReconnect.outcome)
                assertEquals("exec-2", assertIs<EnvironmentOperationResult.ShellOutput>(secondSuccess.result).output)
                assertEquals(2, executionCount)
            } finally {
                daemon.shutdown()
            }
        } finally {
            server.close()
        }
    }

    @Test
    fun concurrencyLimitRejectsOverflowWithoutExecutingHandler(): Unit = runBlocking {
        val envId = EnvironmentId("env-concurrency-01")
        val server = MockBackendWsServer(heartbeatIntervalMillis = 500L)
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        var invokedCount = 0

        val blockingExecutor = object : ClientAgentExecutor {
            override suspend fun execute(
                callId: ExecutionCallId,
                agentId: AgentId?,
                operation: EnvironmentOperation,
                injectedEnv: Map<String, String>,
            ): EnvironmentOperationResult {
                invokedCount += 1
                firstStarted.complete(Unit)
                releaseFirst.await()
                return EnvironmentOperationResult.ShellOutput(null, null, "done", 0, false)
            }

            override suspend fun cancelCall(callId: ExecutionCallId) = Unit
            override suspend fun cleanupDisconnected() = Unit
            override val terminalOutputPushes: Flow<EnvironmentControlFrame.TerminalOutputPush> = emptyFlow()
            override val terminalExitPushes: Flow<EnvironmentControlFrame.TerminalExitedPush> = emptyFlow()
            override fun close() = Unit
        }

        try {
            val baseUrl = server.start()
            val daemon = ClientAgentDaemon(
                config = ClientAgentConfig(
                    backendUrl = baseUrl,
                    token = "concurrency-token",
                    environmentId = envId,
                    displayName = "Single Slot Node",
                    capabilities = EnvironmentCapabilities(
                        maxConcurrentCalls = 1,
                    ),
                    allowInsecureLoopback = true,
                    reconnectDelayMillis = 100L,
                ),
                executor = blockingExecutor,
            )
            daemon.start()
            try {
                server.awaitConnection(envId, ConnectionGeneration(1L))
                val op = EnvironmentOperation.ExecCommand(command = "echo slot", workingDirectory = "/tmp")

                val call1 = ExecutionCallId("call-slot-1")
                val call2 = ExecutionCallId("call-slot-2")
                server.dispatch(envId, call1, op)
                withTimeout(5_000L) { firstStarted.await() }

                // Second concurrent call exceeds maxConcurrentCalls = 1 -> ToolError immediately.
                server.dispatch(envId, call2, op)
                val overflowResult = server.awaitResult(call2)
                val overflowError = assertIs<EnvironmentCallOutcome.ToolError>(overflowResult.outcome)
                assertEquals("CONCURRENCY_LIMIT_REACHED", overflowError.code)
                assertEquals(1, invokedCount)

                releaseFirst.complete(Unit)
                val firstResult = server.awaitResult(call1)
                assertIs<EnvironmentCallOutcome.Succeeded>(firstResult.outcome)
            } finally {
                daemon.shutdown()
            }
        } finally {
            server.close()
        }
    }

    @Test
    fun cancelCallTerminatesLongRunningProcessWithZeroLeaks() = runBlocking {
        val tempDir = createTempTestDirectory("kodex-agent-cancel")
        val pidFile = Path(tempDir, "sleep.pid")
        val envId = EnvironmentId("env-cancel-01")
        val server = MockBackendWsServer(heartbeatIntervalMillis = 500L)

        try {
            val baseUrl = server.start()
            val daemon = ClientAgentDaemon(
                ClientAgentConfig(
                    backendUrl = baseUrl,
                    token = "cancel-token",
                    environmentId = envId,
                    displayName = "Cancel Node",
                    allowInsecureLoopback = true,
                    reconnectDelayMillis = 100L,
                ),
            )
            daemon.start()
            try {
                server.awaitConnection(envId, ConnectionGeneration(1L))
                val callId = ExecutionCallId("call-sleep-30")
                server.dispatch(
                    environmentId = envId,
                    callId = callId,
                    operation = EnvironmentOperation.ExecCommand(
                        command = "echo \$\$ > \"${pidFile}\" && exec sleep 30",
                        workingDirectory = tempDir.toString(),
                        tty = false,
                        yieldTimeMillis = 25_000L,
                    ),
                )

                // Wait until the real shell process has written its PID.
                val pid = withTimeout(5_000L) {
                    while (true) {
                        if (SystemCoroutineFileSystem.exists(pidFile)) {
                            val text = runCatching { SystemCoroutineFileSystem.readString(pidFile).trim() }.getOrNull()
                            val parsed = text?.toLongOrNull()
                            if (parsed != null && parsed > 0L) return@withTimeout parsed
                        }
                        delay(25L)
                    }
                    @Suppress("UNREACHABLE_CODE")
                    error("unreachable")
                }

                // Send CancelCall and verify prompt cancellation outcome.
                server.cancelCall(envId, callId, reason = "user-cancelled")
                val result = server.awaitResult(callId, timeoutMillis = 5_000L)
                val cancelled = assertIs<EnvironmentCallOutcome.Cancelled>(result.outcome)
                assertEquals("user-cancelled", cancelled.reason)

                // Verify the child OS process is actually terminated (kill -0 returns non-zero).
                val checkCallId = ExecutionCallId("call-verify-dead")
                server.dispatch(
                    environmentId = envId,
                    callId = checkCallId,
                    operation = EnvironmentOperation.ExecCommand(
                        command = "if kill -0 $pid 2>/dev/null; then echo ALIVE; else echo DEAD; fi",
                        workingDirectory = tempDir.toString(),
                        tty = false,
                        yieldTimeMillis = 5_000L,
                    ),
                )
                val checkResult = server.awaitResult(checkCallId)
                val checkSuccess = assertIs<EnvironmentCallOutcome.Succeeded>(checkResult.outcome)
                val checkOutput = assertIs<EnvironmentOperationResult.ShellOutput>(checkSuccess.result)
                assertTrue(
                    "DEAD" in checkOutput.output,
                    "Expected cancelled process PID $pid to be dead, got: ${checkOutput.output}",
                )
            } finally {
                daemon.shutdown()
            }
        } finally {
            server.close()
            deleteRecursively(tempDir)
        }
    }

    @Test
    fun terminalEnvInjectionDeliversBackendAndCliTokenVariables() = runBlocking {
        val tempDir = createTempTestDirectory("kodex-agent-env")
        val envId = EnvironmentId("env-inject-01")
        val server = MockBackendWsServer(heartbeatIntervalMillis = 500L)

        try {
            val baseUrl = server.start()
            val daemon = ClientAgentDaemon(
                ClientAgentConfig(
                    backendUrl = baseUrl,
                    token = "daemon-auth-token",
                    environmentId = envId,
                    displayName = "Env Injection Node",
                    allowInsecureLoopback = true,
                ),
            )
            daemon.start()
            try {
                server.awaitConnection(envId, ConnectionGeneration(1L))
                val callId = ExecutionCallId("call-env-print")
                val injected = mapOf(
                    "KODEX_BACKEND_URL" to "https://cloud.kodex.example",
                    "KODEX_BACKEND_ID" to "backend-prod-99",
                    "KODEX_AGENT_ID" to "42",
                    "KODEX_BACKEND_TOKEN" to "cli-short-lived-token-xyz",
                )
                server.dispatch(
                    environmentId = envId,
                    callId = callId,
                    agentId = AgentId(42),
                    operation = EnvironmentOperation.ExecCommand(
                        command = "printf '%s|%s|%s|%s\n' \"\$KODEX_BACKEND_URL\" \"\$KODEX_BACKEND_ID\" \"\$KODEX_AGENT_ID\" \"\$KODEX_BACKEND_TOKEN\"",
                        workingDirectory = tempDir.toString(),
                        tty = false,
                        yieldTimeMillis = 5_000L,
                    ),
                    injectedEnv = injected,
                )

                val result = server.awaitResult(callId)
                val succeeded = assertIs<EnvironmentCallOutcome.Succeeded>(result.outcome)
                val shellOut = assertIs<EnvironmentOperationResult.ShellOutput>(succeeded.result)
                assertEquals(0, shellOut.exitCode)
                assertFalse(shellOut.running)
                assertTrue(
                    "${httpBaseUrlFromAgentBackendUrl(baseUrl)}|backend-prod-99|42|cli-short-lived-token-xyz" in shellOut.output,
                    "Unexpected env injection output: ${shellOut.output}",
                )
            } finally {
                daemon.shutdown()
            }
        } finally {
            server.close()
            deleteRecursively(tempDir)
        }
    }

    @Test
    fun backgroundTerminalSessionSupportsWriteStdinReadOutputAndEmitsTerminalExitedPush() = runBlocking {
        val tempDir = createTempTestDirectory("kodex-agent-pty")
        val envId = EnvironmentId("env-pty-01")
        val server = MockBackendWsServer(heartbeatIntervalMillis = 500L)

        try {
            val baseUrl = server.start()
            val daemon = ClientAgentDaemon(
                ClientAgentConfig(
                    backendUrl = baseUrl,
                    token = "pty-token",
                    environmentId = envId,
                    displayName = "PTY Node",
                    allowInsecureLoopback = true,
                ),
            )
            daemon.start()
            try {
                server.awaitConnection(envId, ConnectionGeneration(1L))
                val startCall = ExecutionCallId("call-bg-start")
                server.dispatch(
                    environmentId = envId,
                    callId = startCall,
                    agentId = AgentId(7),
                    operation = EnvironmentOperation.ExecCommand(
                        command = "read line && echo \"GOT:\$line\" && exit 0",
                        workingDirectory = tempDir.toString(),
                        tty = false,
                        yieldTimeMillis = 100L,
                    ),
                )

                val startResult = assertIs<EnvironmentCallOutcome.Succeeded>(server.awaitResult(startCall).outcome)
                val startedShell = assertIs<EnvironmentOperationResult.ShellOutput>(startResult.result)
                assertTrue(startedShell.running, "Expected background session to stay running")
                val sessionId = assertNotNull(startedShell.sessionId)
                val nonce = assertNotNull(startedShell.registrationNonce)

                val writeCall = ExecutionCallId("call-bg-stdin")
                server.dispatch(
                    environmentId = envId,
                    callId = writeCall,
                    agentId = AgentId(7),
                    operation = EnvironmentOperation.WriteStdin(
                        sessionId = sessionId,
                        registrationNonce = nonce,
                        chars = "hello-pty\n",
                        yieldTimeMillis = 3_000L,
                    ),
                )
                val writeResult = assertIs<EnvironmentCallOutcome.Succeeded>(server.awaitResult(writeCall).outcome)
                val writeShell = assertIs<EnvironmentOperationResult.ShellOutput>(writeResult.result)
                assertEquals(0, writeShell.exitCode)
                assertFalse(writeShell.running)
                assertTrue("GOT:hello-pty" in writeShell.output, "Unexpected WriteStdin output: ${writeShell.output}")

                // Verify TerminalExitedPush was forwarded over WSS with generation 1 and exact registrationNonce.
                val push = server.awaitTerminalExitedPush(envId)
                assertEquals(ConnectionGeneration(1L), push.generation)
                assertEquals(AgentId(7), push.agentId)
                assertEquals(sessionId, push.sessionId)
                assertEquals(nonce, push.registrationNonce)
                assertEquals(0, push.exitCode)
                assertTrue("GOT:hello-pty" in push.tailOutput)
            } finally {
                daemon.shutdown()
            }
        } finally {
            server.close()
            deleteRecursively(tempDir)
        }
    }

    @Test
    fun environmentTerminalWithoutAgentIdStreamsTerminalOutputPushAndTerminalExitedPush() = runBlocking {
        val tempDir = createTempTestDirectory("kodex-agent-env-stream")
        val envId = EnvironmentId("env-stream-01")
        val server = MockBackendWsServer(heartbeatIntervalMillis = 500L)

        try {
            val baseUrl = server.start()
            val daemon = ClientAgentDaemon(
                ClientAgentConfig(
                    backendUrl = baseUrl,
                    token = "stream-token",
                    environmentId = envId,
                    displayName = "Stream Node",
                    allowInsecureLoopback = true,
                ),
            )
            daemon.start()
            try {
                server.awaitConnection(envId, ConnectionGeneration(1L))
                val startCall = ExecutionCallId("call-env-stream-start")
                server.dispatch(
                    environmentId = envId,
                    callId = startCall,
                    agentId = null,
                    operation = EnvironmentOperation.ExecCommand(
                        command = "printf 'before\\n'; while [ ! -f emit-stream-chunk ]; do sleep 0.05; done; " +
                            "printf 'stream-chunk\\n'; read line && printf 'done:%s\\n' \"\$line\"",
                        workingDirectory = tempDir.toString(),
                        tty = false,
                        yieldTimeMillis = 100L,
                    ),
                )

                val startResult = assertIs<EnvironmentCallOutcome.Succeeded>(server.awaitResult(startCall).outcome)
                val startedShell = assertIs<EnvironmentOperationResult.ShellOutput>(startResult.result)
                assertTrue(startedShell.running)
                val sessionId = assertNotNull(startedShell.sessionId)
                val nonce = assertNotNull(startedShell.registrationNonce)

                // Release the chunk only once the shell has been promoted to a background session.
                SystemCoroutineFileSystem.writeString(Path(tempDir, "emit-stream-chunk"), "")
                val streamedText = buildString {
                    var chunk = server.awaitTerminalOutputPush(envId)
                    assertEquals(sessionId, chunk.sessionId)
                    assertEquals(nonce, chunk.registrationNonce)
                    append(kotlin.io.encoding.Base64.decode(chunk.dataBase64).decodeToString())
                    while ("stream-chunk" !in this) {
                        chunk = server.awaitTerminalOutputPush(envId)
                        append(kotlin.io.encoding.Base64.decode(chunk.dataBase64).decodeToString())
                    }
                }
                assertTrue("stream-chunk" in streamedText)

                val writeCall = ExecutionCallId("call-env-stream-write")
                server.dispatch(
                    environmentId = envId,
                    callId = writeCall,
                    agentId = null,
                    operation = EnvironmentOperation.WriteStdin(
                        sessionId = sessionId,
                        registrationNonce = nonce,
                        chars = "ok\n",
                        yieldTimeMillis = 3_000L,
                    ),
                )
                val writeResult = assertIs<EnvironmentCallOutcome.Succeeded>(server.awaitResult(writeCall).outcome)
                val writeShell = assertIs<EnvironmentOperationResult.ShellOutput>(writeResult.result)
                assertEquals(0, writeShell.exitCode)
                assertFalse(writeShell.running)

                val exited = server.awaitTerminalExitedPush(envId)
                assertEquals(null, exited.agentId)
                assertEquals(sessionId, exited.sessionId)
                assertEquals(nonce, exited.registrationNonce)
                assertEquals(0, exited.exitCode)
            } finally {
                daemon.shutdown()
            }
        } finally {
            server.close()
            deleteRecursively(tempDir)
        }
    }

    @Test
    fun applyPatchAndReadMediaOperateOnRealLocalFilesAndEnforceMaxBytes(): Unit = runBlocking {
        val tempDir = createTempTestDirectory("kodex-agent-fs")
        val envId = EnvironmentId("env-fs-01")
        val server = MockBackendWsServer(heartbeatIntervalMillis = 500L)

        try {
            val baseUrl = server.start()
            val daemon = ClientAgentDaemon(
                ClientAgentConfig(
                    backendUrl = baseUrl,
                    token = "fs-token",
                    environmentId = envId,
                    displayName = "FS Node",
                    allowInsecureLoopback = true,
                ),
            )
            daemon.start()
            try {
                server.awaitConnection(envId, ConnectionGeneration(1L))

                // 1. ApplyPatch adds and updates real files.
                val patchAddCall = ExecutionCallId("call-patch-add")
                val addPatch = """
                    *** Begin Patch
                    *** Add File: notes.txt
                    +hello world
                    +line two
                    *** End Patch
                """.trimIndent()
                server.dispatch(
                    environmentId = envId,
                    callId = patchAddCall,
                    operation = EnvironmentOperation.ApplyPatch(
                        workingDirectory = tempDir.toString(),
                        patch = addPatch,
                    ),
                )
                val addOutcome = assertIs<EnvironmentCallOutcome.Succeeded>(server.awaitResult(patchAddCall).outcome)
                val added = assertIs<EnvironmentOperationResult.PatchApplied>(addOutcome.result)
                assertTrue(added.affectedFiles.any { "notes.txt" in it })
                assertEquals("hello world\nline two\n", SystemCoroutineFileSystem.readString(Path(tempDir, "notes.txt")))

                val patchUpdateCall = ExecutionCallId("call-patch-update")
                val updatePatch = """
                    *** Begin Patch
                    *** Update File: notes.txt
                    @@
                     hello world
                    -line two
                    +line updated
                    *** End Patch
                """.trimIndent()
                server.dispatch(
                    environmentId = envId,
                    callId = patchUpdateCall,
                    operation = EnvironmentOperation.ApplyPatch(
                        workingDirectory = tempDir.toString(),
                        patch = updatePatch,
                    ),
                )
                val updateOutcome = assertIs<EnvironmentCallOutcome.Succeeded>(server.awaitResult(patchUpdateCall).outcome)
                assertIs<EnvironmentOperationResult.PatchApplied>(updateOutcome.result)
                assertEquals(
                    "hello world\nline updated\n",
                    SystemCoroutineFileSystem.readString(Path(tempDir, "notes.txt")),
                )

                // 2. ReadMedia reads PNG bytes, detects image/png, streams MediaBytes chunks, and enforces maxBytes.
                val pngBytes = byteArrayOf(
                    0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
                    0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
                )
                val pngFile = Path(tempDir, "sample.png")
                SystemCoroutineFileSystem.writeBytes(pngFile, pngBytes)

                val mediaOkCall = ExecutionCallId("call-media-ok")
                server.dispatch(
                    environmentId = envId,
                    callId = mediaOkCall,
                    operation = EnvironmentOperation.ReadMedia(
                        workingDirectory = tempDir.toString(),
                        path = "sample.png",
                        maxBytes = 1024L,
                    ),
                )
                val mediaOkOutcome = assertIs<EnvironmentCallOutcome.Succeeded>(server.awaitResult(mediaOkCall).outcome)
                val mediaRead = assertIs<EnvironmentOperationResult.MediaRead>(mediaOkOutcome.result)
                assertEquals("image/png", mediaRead.mimeType)
                assertEquals(pngBytes.size.toLong(), mediaRead.byteSize)
                assertContentEquals(pngBytes, Base64.decode(mediaRead.dataBase64))

                val mediaTooBigCall = ExecutionCallId("call-media-too-big")
                server.dispatch(
                    environmentId = envId,
                    callId = mediaTooBigCall,
                    operation = EnvironmentOperation.ReadMedia(
                        workingDirectory = tempDir.toString(),
                        path = "sample.png",
                        maxBytes = 8L,
                    ),
                )
                val mediaTooBigOutcome = assertIs<EnvironmentCallOutcome.ToolError>(
                    server.awaitResult(mediaTooBigCall).outcome,
                )
                assertTrue("maxBytes" in mediaTooBigOutcome.message)
            } finally {
                daemon.shutdown()
            }
        } finally {
            server.close()
            deleteRecursively(tempDir)
        }
    }
}
