package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.env.protocol.BackendInstanceId
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentCallOutcome
import io.github.stream29.kodex.env.protocol.EnvironmentCapabilities
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult
import io.github.stream29.kodex.env.protocol.ExecutionCallId
import io.github.stream29.kodex.env.protocol.HandshakeErrorCode
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.ktor.websocket.CloseReason
import io.ktor.websocket.close
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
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
                protocolVersion = TestDaemonProtocolVersion,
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
    fun handshakeDiscoversHostShellsHeartbeatAndGracefulDrainingWorkOverLiveWebSocket(): Unit = runBlocking {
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
            val daemon = ClientAgentDaemon(this, config, null, null, TestDaemonProtocolVersion, env = { null })
            daemon.start()

            val connectedSnapshot = server.awaitConnection(envId, ConnectionGeneration(1L))
            assertEquals("Bearer $token", connectedSnapshot.authorizationHeader)
            assertEquals(envId, connectedSnapshot.hello.environmentId)
            assertEquals(TestDaemonProtocolVersion, connectedSnapshot.hello.protocolVersion)
            val defaultHome = ClientAgentPathResolver(currentOsPlatform(), SystemCoroutineFileSystem).resolveKodexHome(null)
            assertEquals(defaultHome, connectedSnapshot.hello.kodexHome)
            assertEquals("Linux Dev Box", connectedSnapshot.hello.displayName)
            assertEquals(backendId, connectedSnapshot.hello.expectedBackendInstanceId)
            assertTrue(connectedSnapshot.hello.discoveredShells.isNotEmpty(), "Expected host shells in AgentHello")
            assertNotNull(connectedSnapshot.hello.hostDefaultShell)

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
    fun aWelcomeWithADifferentVersionIsNotAdmitted(): Unit = runBlocking {
        MockBackendWsServer(welcomeProtocolVersion = "9.9.9-test").use { server ->
            val daemon = ClientAgentDaemon(
                this,
                ClientAgentConfig(server.start(), "test-token", EnvironmentId("mismatched-welcome"), "Mismatch", allowInsecureLoopback = true),
                null, null, TestDaemonProtocolVersion,
                createAutoUpdater = { null },
            )
            try {
                daemon.start()
                val rejected = withTimeout(5_000L) { daemon.state.first { it is ClientAgentSessionState.Rejected } }
                assertEquals(HandshakeErrorCode.UNSUPPORTED_PROTOCOL, assertIs<ClientAgentSessionState.Rejected>(rejected).code)
            } finally {
                daemon.shutdown()
            }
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
                    protocolVersion = TestDaemonProtocolVersion,
                )
                daemon.start()

                val rejected = withTimeout(5_000L) {
                    daemon.state.first { it is ClientAgentSessionState.Rejected }
                }
                val rejectedState = assertIs<ClientAgentSessionState.Rejected>(rejected)
                assertEquals(code, rejectedState.code)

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
                return EnvironmentOperationResult.OneShotCommandOutput(
                    exitCode = 0,
                    output = "exec-$executionCount",
                    timedOut = false,
                    outputTruncated = false,
                )
            }

            override suspend fun cancelCall(callId: ExecutionCallId) = Unit
            override suspend fun cleanupDisconnected() = Unit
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
                protocolVersion = TestDaemonProtocolVersion,
            )
            daemon.start()

            try {
                server.awaitConnection(envId, ConnectionGeneration(1L))
                val callId = ExecutionCallId("call-dup-1")
                val op = EnvironmentOperation.RunOneShotCommand(executable = "echo", arguments = listOf("once"), workingDirectory = "/tmp")

                server.dispatch(envId, callId, op)
                val first = server.awaitResult(callId)
                assertEquals(ConnectionGeneration(1L), first.generation)
                val firstSuccess = assertIs<EnvironmentCallOutcome.Succeeded>(first.outcome)
                assertEquals("exec-1", assertIs<EnvironmentOperationResult.OneShotCommandOutput>(firstSuccess.result).output)
                assertEquals(1, executionCount)

                val duplicateDeferred = server.sendDuplicateDispatch(envId, callId, op, ConnectionGeneration(1L))
                val duplicate = withTimeout(5_000L) { duplicateDeferred.await() }
                assertEquals(ConnectionGeneration(1L), duplicate.generation)
                assertIs<EnvironmentCallOutcome.DuplicateRejected>(duplicate.outcome)
                assertEquals(1, executionCount, "Duplicate callId on same generation must not re-execute")

                server.forceDropConnection(envId)
                server.awaitConnection(envId, ConnectionGeneration(2L))

                server.dispatch(envId, callId, op)
                val afterReconnect = server.awaitResult(callId)
                assertEquals(ConnectionGeneration(2L), afterReconnect.generation)
                val secondSuccess = assertIs<EnvironmentCallOutcome.Succeeded>(afterReconnect.outcome)
                assertEquals("exec-2", assertIs<EnvironmentOperationResult.OneShotCommandOutput>(secondSuccess.result).output)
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
                return EnvironmentOperationResult.SpawnTerminalStarted
            }

            override suspend fun cancelCall(callId: ExecutionCallId) = Unit
            override suspend fun cleanupDisconnected() = Unit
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
                    capabilities = EnvironmentCapabilities(maxConcurrentCalls = 1),
                    allowInsecureLoopback = true,
                    reconnectDelayMillis = 100L,
                ),
                executor = blockingExecutor,
                protocolVersion = TestDaemonProtocolVersion,
            )
            daemon.start()
            try {
                server.awaitConnection(envId, ConnectionGeneration(1L))
                val op = EnvironmentOperation.SpawnTerminal(
                    terminalId = EnvironmentTerminalRef.random(),
                    command = "echo slot",
                    workingDirectory = "/tmp",
                    shellSpec = testDirectShellSpec(),
                )

                val call1 = ExecutionCallId("call-slot-1")
                val call2 = ExecutionCallId("call-slot-2")
                server.dispatch(envId, call1, op)
                withTimeout(5_000L) { firstStarted.await() }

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
    fun cancelCallTerminatesLongRunningOneShotProcessWithZeroLeaks() = runBlocking {
        if (currentOsPlatform() == OsPlatform.Windows) return@runBlocking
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
                protocolVersion = TestDaemonProtocolVersion,
            )
            daemon.start()
            try {
                server.awaitConnection(envId, ConnectionGeneration(1L))
                val callId = ExecutionCallId("call-sleep-30")
                server.dispatch(
                    environmentId = envId,
                    callId = callId,
                    operation = EnvironmentOperation.RunOneShotCommand(
                        executable = "/bin/sh",
                        arguments = listOf("-c", "echo \$\$ > \"${pidFile}\" && exec sleep 30"),
                        workingDirectory = tempDir.toString(),
                        timeoutMillis = 25_000L,
                    ),
                )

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

                server.cancelCall(envId, callId, reason = "user-cancelled")
                val result = server.awaitResult(callId, timeoutMillis = 5_000L)
                val cancelled = assertIs<EnvironmentCallOutcome.Cancelled>(result.outcome)
                assertEquals("user-cancelled", cancelled.reason)

                val checkCallId = ExecutionCallId("call-verify-dead")
                server.dispatch(
                    environmentId = envId,
                    callId = checkCallId,
                    operation = EnvironmentOperation.RunOneShotCommand(
                        executable = "/bin/sh",
                        arguments = listOf("-c", "if kill -0 $pid 2>/dev/null; then echo ALIVE; else echo DEAD; fi"),
                        workingDirectory = tempDir.toString(),
                        timeoutMillis = 5_000L,
                    ),
                )
                val checkResult = server.awaitResult(checkCallId)
                val checkSuccess = assertIs<EnvironmentCallOutcome.Succeeded>(checkResult.outcome)
                val checkOutput = assertIs<EnvironmentOperationResult.OneShotCommandOutput>(checkSuccess.result)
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
    fun runOneShotCommandEnforcesTimeoutTruncationAndZeroCredentialInjection() = runBlocking {
        if (currentOsPlatform() == OsPlatform.Windows) return@runBlocking
        val tempDir = createTempTestDirectory("kodex-agent-oneshot")
        val envId = EnvironmentId("env-oneshot-01")
        val server = MockBackendWsServer(heartbeatIntervalMillis = 500L)

        try {
            val baseUrl = server.start()
            val daemon = ClientAgentDaemon(
                ClientAgentConfig(
                    backendUrl = baseUrl,
                    token = "oneshot-secret-token",
                    environmentId = envId,
                    displayName = "OneShot Node",
                    allowInsecureLoopback = true,
                ),
                protocolVersion = TestDaemonProtocolVersion,
            )
            daemon.start()
            try {
                server.awaitConnection(envId, ConnectionGeneration(1L))

                // 1. Credential-free: even if caller passed injectedEnv, RunOneShotCommand strips it.
                val envCall = ExecutionCallId("call-oneshot-env")
                server.dispatch(
                    environmentId = envId,
                    callId = envCall,
                    operation = EnvironmentOperation.RunOneShotCommand(
                        executable = "/bin/sh",
                        arguments = listOf("-c", "printf 'TOK=%s' \"\${KODEX_BACKEND_TOKEN:-NONE}\""),
                        workingDirectory = tempDir.toString(),
                        timeoutMillis = 5_000L,
                    ),
                    injectedEnv = mapOf("KODEX_BACKEND_TOKEN" to "should-never-leak"),
                )
                val envOut = assertIs<EnvironmentOperationResult.OneShotCommandOutput>(
                    assertIs<EnvironmentCallOutcome.Succeeded>(server.awaitResult(envCall).outcome).result,
                )
                assertEquals(0, envOut.exitCode)
                assertEquals("TOK=NONE", envOut.output)
                assertFalse(envOut.timedOut)
                assertFalse(envOut.outputTruncated)

                // 2. Output truncation at maxOutputBytes.
                val truncCall = ExecutionCallId("call-oneshot-trunc")
                server.dispatch(
                    environmentId = envId,
                    callId = truncCall,
                    operation = EnvironmentOperation.RunOneShotCommand(
                        executable = "/bin/sh",
                        arguments = listOf("-c", "head -c 200 /dev/zero | tr '\\0' 'A'"),
                        workingDirectory = tempDir.toString(),
                        timeoutMillis = 5_000L,
                        maxOutputBytes = 64,
                    ),
                )
                val truncOut = assertIs<EnvironmentOperationResult.OneShotCommandOutput>(
                    assertIs<EnvironmentCallOutcome.Succeeded>(server.awaitResult(truncCall).outcome).result,
                )
                assertEquals(0, truncOut.exitCode)
                assertTrue(truncOut.outputTruncated)
                assertEquals(64, truncOut.output.length)

                // 3. Timeout kills process and sets timedOut = true, exitCode = null.
                val timeoutCall = ExecutionCallId("call-oneshot-timeout")
                server.dispatch(
                    environmentId = envId,
                    callId = timeoutCall,
                    operation = EnvironmentOperation.RunOneShotCommand(
                        executable = "/bin/sh",
                        arguments = listOf("-c", "printf partial; exec sleep 30"),
                        workingDirectory = tempDir.toString(),
                        timeoutMillis = 250L,
                    ),
                )
                val timeoutOut = assertIs<EnvironmentOperationResult.OneShotCommandOutput>(
                    assertIs<EnvironmentCallOutcome.Succeeded>(server.awaitResult(timeoutCall).outcome).result,
                )
                assertTrue(timeoutOut.timedOut)
                assertNull(timeoutOut.exitCode)
            } finally {
                daemon.shutdown()
            }
        } finally {
            server.close()
            deleteRecursively(tempDir)
        }
    }

    @Test
    fun terminalEnvInjectionAndOrderedHttpReportingDeliverOutputAndExit() = runBlocking {
        val tempDir = createTempTestDirectory("kodex-agent-env")
        val envId = EnvironmentId("env-inject-01")
        val token = "daemon-auth-token"
        val server = MockBackendWsServer(heartbeatIntervalMillis = 500L)

        try {
            val baseUrl = server.start()
            val daemon = ClientAgentDaemon(
                ClientAgentConfig(
                    backendUrl = baseUrl,
                    token = token,
                    environmentId = envId,
                    displayName = "Env Injection Node",
                    allowInsecureLoopback = true,
                ),
                protocolVersion = TestDaemonProtocolVersion,
            )
            daemon.start()
            try {
                server.awaitConnection(envId, ConnectionGeneration(1L))
                val terminalRef = EnvironmentTerminalRef.random()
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
                    operation = EnvironmentOperation.SpawnTerminal(
                        terminalId = terminalRef,
                        command = "printf '%s|%s|%s|%s\\n' \"\$KODEX_BACKEND_URL\" \"\$KODEX_BACKEND_ID\" \"\$KODEX_AGENT_ID\" \"\$KODEX_BACKEND_TOKEN\"",
                        workingDirectory = tempDir.toString(),
                        shellSpec = testDirectShellSpec(),
                        login = false,
                        tty = false,
                    ),
                    injectedEnv = injected,
                )

                val result = server.awaitResult(callId)
                val succeeded = assertIs<EnvironmentCallOutcome.Succeeded>(result.outcome)
                assertEquals(EnvironmentOperationResult.SpawnTerminalStarted, succeeded.result)

                val exited = server.awaitTerminalExit(terminalRef)
                assertEquals(0, exited.exitCode)
                assertTrue(
                    "${httpBaseUrlFromAgentBackendUrl(baseUrl)}|backend-prod-99|42|cli-short-lived-token-xyz" in exited.output,
                    "Unexpected env injection output: ${exited.output}",
                )
                assertTrue(server.terminalAuthHeaders(terminalRef).all { it == "Bearer $token" })
            } finally {
                daemon.shutdown()
            }
        } finally {
            server.close()
            deleteRecursively(tempDir)
        }
    }

    @Test
    fun remoteTerminalSupportsWriteTerminalShortWsDisconnectSurvivalAnd410GoneKill() = runBlocking {
        if (currentOsPlatform() == OsPlatform.Windows) return@runBlocking
        val tempDir = createTempTestDirectory("kodex-agent-http-term")
        val envId = EnvironmentId("env-http-term-01")
        val server = MockBackendWsServer(heartbeatIntervalMillis = 500L)

        try {
            val baseUrl = server.start()
            val daemon = ClientAgentDaemon(
                ClientAgentConfig(
                    backendUrl = baseUrl,
                    token = "http-term-token",
                    environmentId = envId,
                    displayName = "HTTP Term Node",
                    allowInsecureLoopback = true,
                    reconnectDelayMillis = 80L,
                ),
                protocolVersion = TestDaemonProtocolVersion,
            )
            daemon.start()
            try {
                server.awaitConnection(envId, ConnectionGeneration(1L))

                // 1. Spawn interactive terminal, survive short WS disconnect, then write & exit cleanly.
                val ref1 = EnvironmentTerminalRef.random()
                server.failNextTerminalReports(ref1, count = 1) // verify backoff retry on transient 503
                val startCall = ExecutionCallId("call-bg-start")
                server.dispatch(
                    environmentId = envId,
                    callId = startCall,
                    agentId = AgentId(7),
                    operation = EnvironmentOperation.SpawnTerminal(
                        terminalId = ref1,
                        command = "printf 'READY\\n'; read line && printf 'GOT:%s\\n' \"\$line\" && exit 0",
                        workingDirectory = tempDir.toString(),
                        shellSpec = testDirectShellSpec(),
                        login = false,
                        tty = false,
                    ),
                )
                assertEquals(
                    EnvironmentOperationResult.SpawnTerminalStarted,
                    assertIs<EnvironmentCallOutcome.Succeeded>(server.awaitResult(startCall).outcome).result,
                )
                server.awaitTerminalOutputContaining(ref1, "READY")

                // Force WS drop and reconnect to generation 2; terminal MUST stay alive!
                server.forceDropConnection(envId)
                server.awaitConnection(envId, ConnectionGeneration(2L))

                val writeCall = ExecutionCallId("call-bg-stdin")
                server.dispatch(
                    environmentId = envId,
                    callId = writeCall,
                    agentId = AgentId(7),
                    operation = EnvironmentOperation.WriteTerminal(
                        terminalId = ref1,
                        chars = "survived-disconnect\n",
                        closeInput = true,
                    ),
                )
                assertEquals(
                    EnvironmentOperationResult.WriteTerminalAccepted,
                    assertIs<EnvironmentCallOutcome.Succeeded>(server.awaitResult(writeCall).outcome).result,
                )
                val exit1 = server.awaitTerminalExit(ref1)
                assertEquals(0, exit1.exitCode)
                assertTrue("GOT:survived-disconnect" in exit1.output, exit1.output)

                // 2. 410 Gone from HTTP report kills remote process tree immediately.
                val ref2 = EnvironmentTerminalRef.random()
                val pidFile = Path(tempDir, "gone.pid")
                val startGone = ExecutionCallId("call-gone-start")
                server.dispatch(
                    environmentId = envId,
                    callId = startGone,
                    operation = EnvironmentOperation.SpawnTerminal(
                        terminalId = ref2,
                        command = "echo \$\$ > \"${pidFile}\"; printf 'TICK1\\n'; while true; do sleep 0.1; printf 'TICK\\n'; done",
                        workingDirectory = tempDir.toString(),
                        shellSpec = testDirectShellSpec(),
                        login = false,
                        tty = false,
                    ),
                )
                assertEquals(
                    EnvironmentOperationResult.SpawnTerminalStarted,
                    assertIs<EnvironmentCallOutcome.Succeeded>(server.awaitResult(startGone).outcome).result,
                )
                server.awaitTerminalOutputContaining(ref2, "TICK1")
                val pid = SystemCoroutineFileSystem.readString(pidFile).trim().toLong()
                server.markTerminalGone(ref2)

                // Wait for the next chunk report to hit 410 Gone and kill the process tree.
                withTimeout(5_000L) {
                    while (true) {
                        val checkId = ExecutionCallId("call-check-gone-${kotlin.random.Random.nextInt()}")
                        server.dispatch(
                            environmentId = envId,
                            callId = checkId,
                            operation = EnvironmentOperation.RunOneShotCommand(
                                executable = "/bin/sh",
                                arguments = listOf("-c", "if kill -0 $pid 2>/dev/null; then echo ALIVE; else echo DEAD; fi"),
                                workingDirectory = tempDir.toString(),
                            ),
                        )
                        val out = assertIs<EnvironmentOperationResult.OneShotCommandOutput>(
                            assertIs<EnvironmentCallOutcome.Succeeded>(server.awaitResult(checkId).outcome).result,
                        )
                        if ("DEAD" in out.output) break
                        delay(100L)
                    }
                }
            } finally {
                daemon.shutdown()
            }
        } finally {
            server.close()
            deleteRecursively(tempDir)
        }
    }

    @Test
    fun applyPatchAndStatOperateOnRealLocalFiles(): Unit = runBlocking {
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
                protocolVersion = TestDaemonProtocolVersion,
            )
            daemon.start()
            try {
                server.awaitConnection(envId, ConnectionGeneration(1L))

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

                val statCall = ExecutionCallId("call-file-stat")
                server.dispatch(
                    environmentId = envId,
                    callId = statCall,
                    operation = EnvironmentOperation.StatFile(
                        workingDirectory = tempDir.toString(),
                        path = "notes.txt",
                    ),
                )
                val stat = assertIs<EnvironmentOperationResult.FileStat>(
                    assertIs<EnvironmentCallOutcome.Succeeded>(server.awaitResult(statCall).outcome).result,
                )
                assertTrue(stat.exists)
                assertEquals("hello world\nline updated\n".length.toLong(), stat.sizeBytes)
                assertNull(stat.sha256)
            } finally {
                daemon.shutdown()
            }
        } finally {
            server.close()
            deleteRecursively(tempDir)
        }
    }
}
