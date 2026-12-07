package io.github.stream29.kodex.env.protocol

import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import kotlinx.serialization.SerializationException
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class EnvironmentControlFramesTest {
    @Test
    fun acpBridgeCommandIsRequiredButArgsAndEnvironmentAreOptional() {
        val open = EnvironmentControlFrame.AcpBridgeOpen(ConnectionGeneration(1L), "bridge", "acp-client")
        val wire = EnvironmentControlJson.encodeToString<EnvironmentControlFrame>(open)
        assertTrue("\"command\":\"acp-client\"" in wire)
        assertFalse("\"args\"" in wire)
        assertFalse("\"environment\"" in wire)
        assertEquals(open, EnvironmentControlJson.decodeFromString<EnvironmentControlFrame>(wire))

        val custom = open.copy(
            command = "custom-client",
            args = listOf("acp", "two words"),
            environment = mapOf("KODEX_BACKEND_TOKEN" to "test-secret", "KODEX_ACP_SESSION_ID" to "42"),
        )
        val customWire = EnvironmentControlJson.encodeToString<EnvironmentControlFrame>(custom)
        assertTrue("\"command\":\"custom-client\"" in customWire)
        assertTrue("\"args\":[\"acp\",\"two words\"]" in customWire)
        assertEquals(custom, EnvironmentControlJson.decodeFromString<EnvironmentControlFrame>(customWire))
        assertFalse("test-secret" in custom.toString())
    }

    @Test
    fun acpBridgeRejectsMissingNullAndBlankCommands() {
        for (payload in listOf(
            """{"frame_type":"acp_bridge_open","generation":1,"bridgeId":"bridge"}""",
            """{"frame_type":"acp_bridge_open","generation":1,"bridgeId":"bridge","command":null}""",
        )) {
            assertFailsWith<SerializationException> {
                EnvironmentControlJson.decodeFromString<EnvironmentControlFrame>(payload)
            }
        }
        for (command in listOf("", " \t")) {
            assertFailsWith<IllegalArgumentException> {
                EnvironmentControlFrame.AcpBridgeOpen(ConnectionGeneration(1L), "bridge", command)
            }
            val encodedCommand = EnvironmentControlJson.encodeToString(command)
            assertFailsWith<IllegalArgumentException> {
                EnvironmentControlJson.decodeFromString<EnvironmentControlFrame>(
                    """{"frame_type":"acp_bridge_open","generation":1,"bridgeId":"bridge","command":$encodedCommand}""",
                )
            }
        }
    }

    @Test
    fun identityValueClassesEnforceBoundsAndFormatting() {
        val backendId = BackendInstanceId("backend-uuid-01")
        val envId = EnvironmentId("env-macbook-01")
        val gen1 = ConnectionGeneration(1L)
        val gen2 = gen1.next()
        val callId = ExecutionCallId("call-0001")

        assertEquals("backend-uuid-01", backendId.toString())
        assertEquals("env-macbook-01", envId.toString())
        assertEquals("1", gen1.toString())
        assertEquals(2L, gen2.value)
        assertTrue(gen1 < gen2)
        assertEquals("call-0001", callId.toString())

        assertFailsWith<IllegalArgumentException> { BackendInstanceId("   ") }
        assertFailsWith<IllegalArgumentException> { BackendInstanceId("a".repeat(129)) }
        assertFailsWith<IllegalArgumentException> { EnvironmentId("") }
        assertFailsWith<IllegalArgumentException> { EnvironmentId("e".repeat(129)) }
        assertFailsWith<IllegalArgumentException> { ConnectionGeneration(0L) }
        assertFailsWith<IllegalArgumentException> { ConnectionGeneration(-5L) }
        assertFailsWith<IllegalArgumentException> { ExecutionCallId(" ") }
        assertFailsWith<IllegalArgumentException> { ExecutionCallId("c".repeat(129)) }

        assertFailsWith<IllegalArgumentException> {
            EnvironmentCapabilities(maxFrameBytes = 0)
        }
        assertFailsWith<IllegalArgumentException> {
            EnvironmentCapabilities(maxConcurrentCalls = 0)
        }
    }

    @Test
    fun allEnvironmentControlFramesRoundTripThroughJson() {
        val envId = EnvironmentId("env-linux-dev")
        val backendId = BackendInstanceId("backend-prod-1")
        val gen = ConnectionGeneration(3L)
        val callId = ExecutionCallId("call-42")
        val capabilities = EnvironmentCapabilities(
            maxFrameBytes = DefaultEnvironmentMaxFrameBytes,
            maxConcurrentCalls = DefaultEnvironmentMaxConcurrentCalls,
        )

        val frames: List<EnvironmentControlFrame> = listOf(
            EnvironmentControlFrame.AgentHello(
                protocolVersion = EnvironmentControlProtocolVersion,
                expectedBackendInstanceId = backendId,
                environmentId = envId,
                displayName = "Workstation Linux",
                osPlatform = OsPlatform.Linux,
                hostname = "dev-box.local",
                capabilities = capabilities,
            ),
            EnvironmentControlFrame.BackendWelcome(
                protocolVersion = EnvironmentControlProtocolVersion,
                backendInstanceId = backendId,
                environmentId = envId,
                connectionGeneration = gen,
                heartbeatIntervalMillis = DefaultEnvironmentHeartbeatIntervalMillis,
                deadTimeoutMillis = DefaultEnvironmentDeadTimeoutMillis,
            ),
            EnvironmentControlFrame.HandshakeRejected(
                code = HandshakeErrorCode.BACKEND_INSTANCE_MISMATCH,
                message = "Expected backend-a but connected to backend-b",
            ),
            EnvironmentControlFrame.Heartbeat(
                generation = gen,
                timestampEpochMillis = 1_760_000_000_000L,
            ),
            EnvironmentControlFrame.AgentDraining(
                generation = gen,
                reason = "SIGTERM received",
            ),
            EnvironmentControlFrame.DispatchCall(
                callId = callId,
                generation = gen,
                agentId = AgentId(7),
                operation = EnvironmentOperation.ExecCommand(
                    command = "git status",
                    workingDirectory = "/home/user/repo",
                    shell = "/bin/bash",
                    login = true,
                    tty = false,
                    yieldTimeMillis = 5_000L,
                    maxOutputTokens = 2048,
                ),
                injectedEnv = mapOf(
                    "KODEX_AGENT_ID" to "7",
                    "KODEX_BACKEND_URL" to "https://kodex.example.com",
                ),
            ),
            EnvironmentControlFrame.CancelCall(
                callId = callId,
                generation = gen,
                reason = "user aborted turn",
            ),
            EnvironmentControlFrame.CallResult(
                callId = callId,
                generation = gen,
                outcome = EnvironmentCallOutcome.Succeeded(
                    result = EnvironmentOperationResult.ShellOutput(
                        sessionId = 9,
                        registrationNonce = "nonce-123",
                        output = "clean working tree",
                        exitCode = 0,
                        running = false,
                        totalBytes = 18uL,
                        originalTokenCount = 5L,
                    ),
                ),
            ),
            EnvironmentControlFrame.TerminalOutputPush(
                generation = gen,
                sessionId = 9,
                registrationNonce = "nonce-123",
                offset = 18uL,
                dataBase64 = "c3Rkb3V0Cg==",
                omittedByteCount = 0uL,
            ),
            EnvironmentControlFrame.TerminalExitedPush(
                generation = gen,
                agentId = AgentId(7),
                sessionId = 9,
                registrationNonce = "nonce-123",
                commandName = "gradle test",
                tailOutput = "BUILD SUCCESSFUL",
                exitCode = 0,
            ),
            EnvironmentControlFrame.TerminalExitedPush(
                generation = gen,
                agentId = null,
                sessionId = 10,
                registrationNonce = "nonce-456",
                commandName = "sleep 1",
                tailOutput = "",
                exitCode = 0,
            ),
            EnvironmentControlFrame.AcpBridgeOpen(
                generation = gen,
                bridgeId = "bridge-1",
                command = "acp-client",
            ),
            EnvironmentControlFrame.AcpBridgeClose(
                generation = gen,
                bridgeId = "bridge-1",
            ),
            EnvironmentControlFrame.AcpStreamChunk(
                generation = gen,
                bridgeId = "bridge-1",
                dataBase64 = "eyJqc29ucnBjIjoiMi4wIn0K",
            ),
            EnvironmentControlFrame.AcpBridgeStatePush(
                generation = gen,
                bridgeId = "bridge-1",
                state = AcpBridgeState.Ready,
            ),
            EnvironmentControlFrame.AcpBridgeStatePush(
                generation = gen,
                bridgeId = "bridge-1",
                state = AcpBridgeState.Exited(exitCode = 1, message = "agy exited"),
            ),
        )

        for (frame in frames) {
            val encoded = EnvironmentControlJson.encodeToString<EnvironmentControlFrame>(frame)
            assertTrue("\"frame_type\"" in encoded, "Missing frame_type discriminator in: $encoded")
            val decoded = EnvironmentControlJson.decodeFromString<EnvironmentControlFrame>(encoded)
            assertEquals(frame, decoded)
        }

        val helloJson = EnvironmentControlJson.encodeToString<EnvironmentControlFrame>(frames.first())
        assertFalse("token" in helloJson.lowercase(), "AgentHello wire JSON must never carry token fields")
    }

    @Test
    fun allEnvironmentOperationsRoundTripThroughJson() {
        val operations: List<EnvironmentOperation> = listOf(
            EnvironmentOperation.ExecCommand(
                command = "ls -la",
                workingDirectory = "/repo",
            ),
            EnvironmentOperation.WriteStdin(
                sessionId = 1,
                registrationNonce = "nonce-1",
                chars = "y\n",
                yieldTimeMillis = 300L,
                maxOutputTokens = 512,
            ),
            EnvironmentOperation.CloseShellSession(
                sessionId = 1,
                registrationNonce = "nonce-a",
            ),
            EnvironmentOperation.ApplyPatch(
                workingDirectory = "/repo",
                patch = "*** Begin Patch\n*** End Patch",
            ),
            EnvironmentOperation.ReadMedia(
                workingDirectory = "/repo",
                path = "diagram.png",
                maxBytes = 1024L * 1024L,
            ),
            EnvironmentOperation.ValidateDirectory(
                path = "/repo",
            ),
            EnvironmentOperation.ListDirectories(
                path = "/repo",
            ),
            EnvironmentOperation.ScanEnvironmentContext(
                workingDirectory = "/repo",
                sources = AgentContextSourceSettings(codexHomeEnabled = false),
            ),
            EnvironmentOperation.InvokeEnvironmentHook(
                hookName = "on_turn_finished",
                command = "notify-send",
                payloadJson = """{"status":"ok"}""",
            ),
        )

        for (operation in operations) {
            val encoded = EnvironmentControlJson.encodeToString<EnvironmentOperation>(operation)
            val decoded = EnvironmentControlJson.decodeFromString<EnvironmentOperation>(encoded)
            assertEquals(operation, decoded)
        }
    }

    @Test
    fun allOperationResultsAndCallOutcomesRoundTripThroughJson() {
        val results: List<EnvironmentOperationResult> = listOf(
            EnvironmentOperationResult.ShellOutput(
                sessionId = 4,
                registrationNonce = "nonce-4",
                output = "ok",
                exitCode = 0,
                running = false,
                totalBytes = 2uL,
                originalTokenCount = 1L,
            ),
            EnvironmentOperationResult.PatchApplied(
                summary = "Updated 1 file",
                affectedFiles = listOf("src/Main.kt"),
            ),
            EnvironmentOperationResult.MediaRead(
                mimeType = "image/png",
                dataBase64 = "iVBORw0KGgo=",
                byteSize = 8L,
            ),
            EnvironmentOperationResult.DirectoryValidation(
                valid = true,
                canonicalPath = "/home/user/repo",
                error = null,
                nearestExistingAncestor = null,
            ),
            EnvironmentOperationResult.DirectoryListing(
                path = "/home/user/repo",
                parentPath = "/home/user",
                entries = listOf("src", "build.gradle.kts"),
            ),
            EnvironmentOperationResult.EnvironmentContextScanned(
                canonicalWorkingDirectory = "/home/user/repo",
                files = listOf(
                    DiscoveredContextFile(
                        path = "/home/user/repo/AGENTS.md",
                        scope = "project",
                        kind = "agents_md",
                        content = "# Rules",
                    ),
                ),
            ),
            EnvironmentOperationResult.HookInvoked(exitCode = 0),
        )

        for (result in results) {
            val encoded = EnvironmentControlJson.encodeToString<EnvironmentOperationResult>(result)
            val decoded = EnvironmentControlJson.decodeFromString<EnvironmentOperationResult>(encoded)
            assertEquals(result, decoded)
        }

        val outcomes: List<EnvironmentCallOutcome> = listOf(
            EnvironmentCallOutcome.Succeeded(results.first()),
            EnvironmentCallOutcome.ToolError(message = "patch conflict", code = "PATCH_CONFLICT"),
            EnvironmentCallOutcome.Cancelled(reason = "timeout"),
            EnvironmentCallOutcome.DuplicateRejected(message = "already executed in generation 2"),
        )

        for (outcome in outcomes) {
            val encoded = EnvironmentControlJson.encodeToString<EnvironmentCallOutcome>(outcome)
            val decoded = EnvironmentControlJson.decodeFromString<EnvironmentCallOutcome>(encoded)
            assertEquals(outcome, decoded)
        }
    }

    @Test
    fun descriptorRoundTripsAndUnknownKeysFail() {
        val descriptor = EnvironmentDescriptor(
            environmentId = EnvironmentId("env-win-01"),
            displayName = "Windows Workstation",
            osPlatform = OsPlatform.Windows,
            hostname = "WIN-DEV",
            capabilities = EnvironmentCapabilities(),
            status = EnvironmentStatus.Online,
            connectionGeneration = ConnectionGeneration(5L),
            lastHeartbeatEpochMillis = 1_760_000_123_000L,
        )
        val encodedDescriptor = EnvironmentControlJson.encodeToString(descriptor)
        assertEquals(descriptor, EnvironmentControlJson.decodeFromString<EnvironmentDescriptor>(encodedDescriptor))

        val unknownFieldPayload =
            """{"frame_type":"heartbeat","generation":1,"timestampEpochMillis":100,"unexpected":true}"""
        assertFailsWith<SerializationException> {
            EnvironmentControlJson.decodeFromString<EnvironmentControlFrame>(unknownFieldPayload)
        }
    }
}
