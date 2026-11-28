package io.github.stream29.kodex.env.protocol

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
            EnvironmentCapabilities(capabilities = emptySet(), maxFrameBytes = 0)
        }
        assertFailsWith<IllegalArgumentException> {
            EnvironmentCapabilities(capabilities = emptySet(), maxConcurrentCalls = 0)
        }
    }

    @Test
    fun allEnvironmentControlFramesRoundTripThroughJson() {
        val envId = EnvironmentId("env-linux-dev")
        val backendId = BackendInstanceId("backend-prod-1")
        val gen = ConnectionGeneration(3L)
        val callId = ExecutionCallId("call-42")
        val capabilities = EnvironmentCapabilities(
            capabilities = EnvironmentCapability.entries.toSet(),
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
            EnvironmentControlFrame.CallChunk(
                callId = callId,
                generation = gen,
                sequence = 12L,
                stream = ChunkStream.Stdout,
                dataBase64 = "aGVsbG8K",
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
                    ),
                ),
            ),
            EnvironmentControlFrame.TerminalExitedPush(
                generation = gen,
                agentId = AgentId(7),
                sessionId = 9,
                commandName = "gradle test",
                tailOutput = "BUILD SUCCESSFUL",
                exitCode = 0,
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
    fun allEnvironmentOperationsRoundTripAndReportRequiredCapability() {
        val expected: List<Pair<EnvironmentOperation, EnvironmentCapability>> = listOf(
            EnvironmentOperation.ExecCommand(
                command = "ls -la",
                workingDirectory = "/repo",
            ) to EnvironmentCapability.Shell,
            EnvironmentOperation.WriteStdin(
                sessionId = 1,
                chars = "y\n",
                yieldTimeMillis = 300L,
                maxOutputTokens = 512,
            ) to EnvironmentCapability.Shell,
            EnvironmentOperation.ReadShellOutput(
                sessionId = 1,
                offset = 1024uL,
                limit = 4096u,
                registrationNonce = "nonce-a",
            ) to EnvironmentCapability.Shell,
            EnvironmentOperation.CloseShellSession(
                sessionId = 1,
                registrationNonce = "nonce-a",
            ) to EnvironmentCapability.Shell,
            EnvironmentOperation.ApplyPatch(
                workingDirectory = "/repo",
                patch = "*** Begin Patch\n*** End Patch",
            ) to EnvironmentCapability.Filesystem,
            EnvironmentOperation.ReadMedia(
                workingDirectory = "/repo",
                path = "diagram.png",
                maxBytes = 1024L * 1024L,
            ) to EnvironmentCapability.Filesystem,
            EnvironmentOperation.ValidateDirectory(
                path = "/repo",
            ) to EnvironmentCapability.Directory,
            EnvironmentOperation.ListDirectories(
                path = "/repo",
            ) to EnvironmentCapability.Directory,
            EnvironmentOperation.EvaluateContextPaths(
                workingDirectory = "/repo",
            ) to EnvironmentCapability.ContextDiscovery,
            EnvironmentOperation.ScanEnvironmentContext(
                workingDirectory = "/repo",
                knownFingerprints = mapOf("/repo/AGENTS.md" to "sha256:abc"),
            ) to EnvironmentCapability.ContextDiscovery,
            EnvironmentOperation.ListLocalMcpServers to EnvironmentCapability.LocalMcp,
            EnvironmentOperation.ListLocalMcpTools(
                serverName = "idea",
            ) to EnvironmentCapability.LocalMcp,
            EnvironmentOperation.CallLocalMcpTool(
                serverName = "idea",
                toolName = "execute_tool",
                argumentsJson = """{"name":"status"}""",
            ) to EnvironmentCapability.LocalMcp,
            EnvironmentOperation.ReconnectLocalMcpServer(
                serverName = "idea",
            ) to EnvironmentCapability.LocalMcp,
            EnvironmentOperation.InvokeEnvironmentHook(
                hookName = "on_turn_finished",
                command = "notify-send",
                workingDirectory = "/repo",
                payloadJson = """{"status":"ok"}""",
            ) to EnvironmentCapability.Hooks,
        )

        for ((operation, capability) in expected) {
            assertEquals(capability, operation.requiredCapability)
            val encoded = EnvironmentControlJson.encodeToString<EnvironmentOperation>(operation)
            assertFalse("requiredCapability" in encoded, "Computed requiredCapability must not serialize: $encoded")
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
            ),
            EnvironmentOperationResult.DirectoryListing(
                path = "/home/user/repo",
                parentPath = "/home/user",
                entries = listOf("src", "build.gradle.kts"),
            ),
            EnvironmentOperationResult.ContextPathsEvaluated(
                canonicalWorkingDirectory = "/home/user/repo",
                instructionPaths = listOf("/home/user/repo/AGENTS.md"),
                skillPaths = listOf("/home/user/repo/.agents/skills/build/SKILL.md"),
            ),
            EnvironmentOperationResult.EnvironmentContextScanned(
                canonicalWorkingDirectory = "/home/user/repo",
                files = listOf(
                    DiscoveredContextFile(
                        path = "/home/user/repo/AGENTS.md",
                        scope = "project",
                        kind = "instructions",
                        fingerprint = "sha256:111",
                        content = "# Rules",
                        unchanged = false,
                    ),
                    DiscoveredContextFile(
                        path = "/home/user/.agents/AGENTS.md",
                        scope = "user",
                        kind = "instructions",
                        fingerprint = "sha256:222",
                        content = null,
                        unchanged = true,
                    ),
                ),
            ),
            EnvironmentOperationResult.LocalMcpServers(serversJson = """["idea"]"""),
            EnvironmentOperationResult.LocalMcpTools(toolsJson = """[{"name":"run"}]"""),
            EnvironmentOperationResult.LocalMcpToolResult(
                contentJson = """{"text":"done"}""",
                isError = false,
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
    fun descriptorAndSessionGroupKeyRoundTripAndUnknownKeysFail() {
        val descriptor = EnvironmentDescriptor(
            environmentId = EnvironmentId("env-win-01"),
            displayName = "Windows Workstation",
            osPlatform = OsPlatform.Windows,
            hostname = "WIN-DEV",
            capabilities = EnvironmentCapabilities(setOf(EnvironmentCapability.Shell, EnvironmentCapability.Directory)),
            status = EnvironmentStatus.Online,
            connectionGeneration = ConnectionGeneration(5L),
            lastHeartbeatEpochMillis = 1_760_000_123_000L,
        )
        val encodedDescriptor = EnvironmentControlJson.encodeToString(descriptor)
        assertEquals(descriptor, EnvironmentControlJson.decodeFromString<EnvironmentDescriptor>(encodedDescriptor))

        val key = SessionGroupKey(environmentId = EnvironmentId("env-win-01"), cwd = "C:\\repo")
        val encodedKey = EnvironmentControlJson.encodeToString(key)
        assertEquals(key, EnvironmentControlJson.decodeFromString<SessionGroupKey>(encodedKey))

        val unknownFieldPayload =
            """{"frame_type":"heartbeat","generation":1,"timestampEpochMillis":100,"unexpected":true}"""
        assertFailsWith<SerializationException> {
            EnvironmentControlJson.decodeFromString<EnvironmentControlFrame>(unknownFieldPayload)
        }
    }
}
