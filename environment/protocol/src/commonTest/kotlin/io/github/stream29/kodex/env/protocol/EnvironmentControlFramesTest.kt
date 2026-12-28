package io.github.stream29.kodex.env.protocol

import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.tool.spawnterminal.ScriptRunRef
import io.github.stream29.kodex.utils.shellclient.AutoDetectedShell
import io.github.stream29.kodex.utils.shellclient.ResolvedShellSpec
import io.github.stream29.kodex.utils.shellclient.ShellKind
import kotlinx.serialization.SerializationException
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class EnvironmentControlFramesTest {
    private fun fields(wire: String) = EnvironmentControlJson.parseToJsonElement(wire).jsonObject

    @Test
    fun acpLocalProbeCommandAndCwdAreRequiredButArgsAreOptional() {
        val probe = EnvironmentControlFrame.AcpLocalProbe(ConnectionGeneration(1L), "probe-1", "acp-client", cwd = "/tmp")
        val wire = EnvironmentControlJson.encodeToString<EnvironmentControlFrame>(probe)
        assertEquals(JsonPrimitive("acp-client"), fields(wire)["command"])
        assertEquals(probe, EnvironmentControlJson.decodeFromString<EnvironmentControlFrame>(wire))
        assertEquals(
            probe,
            EnvironmentControlJson.decodeFromString<EnvironmentControlFrame>(
                """{"frame_type":"acp_local_probe","generation":1,"probeId":"probe-1","command":"acp-client","cwd":"/tmp"}""",
            ),
        )

        val custom = probe.copy(
            command = "custom-client",
            args = listOf("acp", "two words"),
        )
        val customWire = EnvironmentControlJson.encodeToString<EnvironmentControlFrame>(custom)
        val customFields = fields(customWire)
        assertEquals(JsonPrimitive("custom-client"), customFields["command"])
        assertEquals(EnvironmentControlJson.parseToJsonElement("""["acp","two words"]"""), customFields["args"])
        assertEquals(custom, EnvironmentControlJson.decodeFromString<EnvironmentControlFrame>(customWire))
    }

    @Test
    fun acpLocalProbeRejectsMissingNullAndBlankCommands() {
        for (payload in listOf(
            """{"frame_type":"acp_local_probe","generation":1,"probeId":"probe-1","cwd":"/tmp"}""",
            """{"frame_type":"acp_local_probe","generation":1,"probeId":"probe-1","command":null,"cwd":"/tmp"}""",
        )) {
            assertFailsWith<SerializationException> {
                EnvironmentControlJson.decodeFromString<EnvironmentControlFrame>(payload)
            }
        }
        for (command in listOf("", " \t")) {
            assertFailsWith<IllegalArgumentException> {
                EnvironmentControlFrame.AcpLocalProbe(ConnectionGeneration(1L), "probe-1", command, cwd = "/tmp")
            }
            val encodedCommand = EnvironmentControlJson.encodeToString(command)
            assertFailsWith<IllegalArgumentException> {
                EnvironmentControlJson.decodeFromString<EnvironmentControlFrame>(
                    """{"frame_type":"acp_local_probe","generation":1,"probeId":"probe-1","command":$encodedCommand,"cwd":"/tmp"}""",
                )
            }
        }
    }

    @Test
    fun identityValueClassesEnforceBoundsAndGenerationOrder() {
        val backendId = BackendInstanceId("backend-uuid-01")
        val envId = EnvironmentId("env-macbook-01")
        val gen1 = ConnectionGeneration(1L)
        val gen2 = gen1.next()
        val callId = ExecutionCallId("call-0001")

        assertEquals(JsonPrimitive("backend-uuid-01"), EnvironmentControlJson.encodeToJsonElement(BackendInstanceId.serializer(), backendId))
        assertEquals(JsonPrimitive("env-macbook-01"), EnvironmentControlJson.encodeToJsonElement(EnvironmentId.serializer(), envId))
        assertEquals(JsonPrimitive(1), EnvironmentControlJson.encodeToJsonElement(ConnectionGeneration.serializer(), gen1))
        assertEquals(2L, gen2.value)
        assertTrue(gen1 < gen2)
        assertEquals(JsonPrimitive("call-0001"), EnvironmentControlJson.encodeToJsonElement(ExecutionCallId.serializer(), callId))

        assertFailsWith<IllegalArgumentException> { BackendInstanceId("   ") }
        assertFailsWith<IllegalArgumentException> { BackendInstanceId("a".repeat(129)) }
        assertFailsWith<IllegalArgumentException> { EnvironmentId("") }
        assertFailsWith<IllegalArgumentException> { EnvironmentId("e".repeat(129)) }
        assertFailsWith<IllegalArgumentException> { ConnectionGeneration(0L) }
        assertFailsWith<IllegalArgumentException> { ConnectionGeneration(-5L) }
        assertFailsWith<IllegalArgumentException> { ExecutionCallId(" ") }
        assertFailsWith<IllegalArgumentException> { ExecutionCallId("c".repeat(129)) }
    }

    @Test
    fun allEnvironmentControlFramesRoundTripThroughJson() {
        val envId = EnvironmentId("env-linux-dev")
        val backendId = BackendInstanceId("backend-prod-1")
        val gen = ConnectionGeneration(3L)
        val callId = ExecutionCallId("call-42")

        val frames: List<EnvironmentControlFrame> = listOf(
            EnvironmentControlFrame.AgentHello(
                protocolVersion = "0.17.0",
                expectedBackendInstanceId = backendId,
                environmentId = envId,
                displayName = "Workstation Linux",
                osPlatform = OsPlatform.Linux,
                hostname = "dev-box.local",
                kodexHome = "/home/dev/var/kodex",
            ),
            EnvironmentControlFrame.BackendWelcome(
                protocolVersion = "0.17.0",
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
                operation = EnvironmentOperation.SpawnTerminal(
                    terminalId = ScriptRunRef("AAAAAAAAAAAAAAAAAAAAAA"),
                    dispatchTicket = "frame-ticket",
                    command = "git status",
                    workingDirectory = "/home/user/repo",
                    shellSpec = ResolvedShellSpec(
                        name = "bash",
                        kind = ShellKind.Bash,
                        executable = "/bin/bash",
                    ),
                    login = true,
                    tty = false,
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
                    result = EnvironmentOperationResult.SpawnTerminalStarted,
                ),
            ),
            EnvironmentControlFrame.AcpBridgeClose(
                generation = gen,
                bridgeId = "bridge-1",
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
            EnvironmentControlFrame.AcpLocalProbe(
                generation = gen,
                probeId = "probe-1",
                command = "acp-client",
                args = listOf("--stdio"),
                cwd = "/work",
            ),
            EnvironmentControlFrame.AcpLocalProbeResult(
                generation = gen,
                probeId = "probe-1",
                outcome = AcpLocalProbeOutcome.Succeeded(emptyList()),
            ),
        )

        for (frame in frames) {
            val encoded = EnvironmentControlJson.encodeToString<EnvironmentControlFrame>(frame)
            assertTrue("frame_type" in fields(encoded))
            val decoded = EnvironmentControlJson.decodeFromString<EnvironmentControlFrame>(encoded)
            assertEquals(frame, decoded)
        }

        val helloJson = EnvironmentControlJson.encodeToString<EnvironmentControlFrame>(frames.first())
        assertFalse("token" in helloJson.lowercase(), "AgentHello wire JSON must never carry token fields")
        val hello = fields(helloJson)
        assertEquals(JsonPrimitive("/home/dev/var/kodex"), hello["kodexHome"])
        assertEquals(JsonPrimitive("0.17.0"), hello["protocolVersion"])
        val welcomeJson = EnvironmentControlJson.encodeToString<EnvironmentControlFrame>(frames[1])
        assertEquals(JsonPrimitive("0.17.0"), fields(welcomeJson)["protocolVersion"])
    }

    @Test
    fun coreEnvironmentOperationsRoundTripThroughJson() {
        val terminalRef = ScriptRunRef("BBBBBBBBBBBBBBBBBBBBBA")
        val operations: List<EnvironmentOperation> = listOf(
            EnvironmentOperation.SpawnTerminal(
                terminalId = terminalRef,
                dispatchTicket = "operation-ticket",
                command = "console.log(process.env.KODEX_CMD)",
                workingDirectory = "/repo",
                shellSpec = ResolvedShellSpec("node", ShellKind.Node, "/usr/bin/node"),
                env = mapOf("KODEX_CMD" to "SELECT '原文';\nSELECT 2;"),
            ),
            EnvironmentOperation.WriteTerminal(
                terminalId = terminalRef,
                chars = "y\n",
                closeInput = false,
            ),
            EnvironmentOperation.KillTerminal(
                terminalId = terminalRef,
            ),
            EnvironmentOperation.RunOneShotCommand(
                executable = "agy",
                arguments = listOf("usage", "--json"),
                workingDirectory = "~",
                timeoutMillis = 15_000L,
                maxOutputBytes = 131_072,
            ),
            EnvironmentOperation.ProbeShells,
            EnvironmentOperation.ApplyPatch(
                workingDirectory = "/repo",
                patch = "*** Begin Patch\n*** End Patch",
            ),
            EnvironmentOperation.ScanEnvironmentContext(
                workingDirectory = "/repo",
                sources = AgentContextSourceSettings(codexHomeEnabled = false),
            ),
            EnvironmentOperation.ScanEnvironmentContext(
                workingDirectory = null,
                sources = AgentContextSourceSettings(
                    agentsHomeEnabled = false,
                    kodexHomeEnabled = false,
                    codexHomeEnabled = false,
                    gitRootEnabled = false,
                    workingDirectoryEnabled = false,
                ),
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
    fun spawnTerminalDefaultsToAnEmptyCommandEnvironment() {
        val wire = """{"frame_type":"spawn_terminal","terminalId":"cli:1","dispatchTicket":"wire-ticket","command":"echo ok","workingDirectory":"/","shellSpec":{"name":"sh","kind":"sh","executable":"/bin/sh"}}"""
        val operation = EnvironmentControlJson.decodeFromString<EnvironmentOperation>(wire) as EnvironmentOperation.SpawnTerminal
        assertEquals(emptyMap(), operation.env)
        val custom = operation.copy(env = mapOf("KODEX_CMD" to "echo original"))
        val encoded = EnvironmentControlJson.encodeToString<EnvironmentOperation>(custom)
        assertEquals(fields("""{"KODEX_CMD":"echo original"}"""), fields(encoded)["env"])
    }

    @Test
    fun coreOperationResultsAndCallOutcomesRoundTripThroughJson() {
        val results: List<EnvironmentOperationResult> = listOf(
            EnvironmentOperationResult.SpawnTerminalStarted,
            EnvironmentOperationResult.WriteTerminalAccepted,
            EnvironmentOperationResult.KillTerminalAccepted,
            EnvironmentOperationResult.OneShotCommandOutput(
                exitCode = 0,
                output = """{"quota":42}""",
                timedOut = false,
                outputTruncated = false,
            ),
            EnvironmentOperationResult.PatchApplied(
                summary = "Updated 1 file",
                affectedFiles = listOf("src/Main.kt"),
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
                workingDirectoryStatus = ContextWorkingDirectoryStatus.Available,
            ),
            EnvironmentOperationResult.EnvironmentContextScanned(
                canonicalWorkingDirectory = null,
                files = listOf(
                    DiscoveredContextFile(
                        path = "/custom/dir /AGENTS.md",
                        scope = "user",
                        kind = "agents_md",
                        content = "# Custom",
                        customRootIndex = 0,
                    ),
                ),
                workingDirectoryStatus = null,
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
        )

        for (outcome in outcomes) {
            val encoded = EnvironmentControlJson.encodeToString<EnvironmentCallOutcome>(outcome)
            val decoded = EnvironmentControlJson.decodeFromString<EnvironmentCallOutcome>(encoded)
            assertEquals(outcome, decoded)
        }
    }

    @Test
    fun contextScanEnforcesCwdStatusBijectionAndCustomRootIndexRules() {
        val customOnly = EnvironmentOperationResult.EnvironmentContextScanned(files = emptyList())
        assertEquals(null, customOnly.canonicalWorkingDirectory)
        assertEquals(null, customOnly.workingDirectoryStatus)
        val customOnlyWire = EnvironmentControlJson.encodeToString<EnvironmentOperationResult>(customOnly)
        assertEquals(customOnly, EnvironmentControlJson.decodeFromString<EnvironmentOperationResult>(customOnlyWire))
        assertEquals(
            customOnly,
            EnvironmentControlJson.decodeFromString<EnvironmentOperationResult>(
                """{"frame_type":"environment_context_scanned","canonicalWorkingDirectory":null,"files":[],"workingDirectoryStatus":null}""",
            ),
        )

        val trailingSpaceOp = EnvironmentOperation.ScanEnvironmentContext(workingDirectory = "/repo ")
        val trailingSpaceWire = EnvironmentControlJson.encodeToString<EnvironmentOperation>(trailingSpaceOp)
        assertEquals(
            trailingSpaceOp,
            EnvironmentControlJson.decodeFromString<EnvironmentOperation>(trailingSpaceWire),
        )
        assertEquals(JsonPrimitive("/repo "), fields(trailingSpaceWire)["workingDirectory"])

        for (invalidCwd in listOf("", "   ", "/repo\u0000bad")) {
            assertFailsWith<IllegalArgumentException> {
                EnvironmentOperation.ScanEnvironmentContext(workingDirectory = invalidCwd)
            }
            val encodedCwd = EnvironmentControlJson.encodeToString(invalidCwd)
            assertFailsWith<IllegalArgumentException> {
                EnvironmentControlJson.decodeFromString<EnvironmentOperation>(
                    """{"frame_type":"scan_environment_context","workingDirectory":$encodedCwd}""",
                )
            }
        }

        assertFailsWith<IllegalArgumentException> {
            DiscoveredContextFile("/a/AGENTS.md", "user", "agents_md", "# Rules", customRootIndex = -1)
        }
        assertFailsWith<IllegalArgumentException> {
            DiscoveredContextFile("/a/AGENTS.md", "project", "agents_md", "# Rules", customRootIndex = 0)
        }
        assertFailsWith<IllegalArgumentException> {
            EnvironmentControlJson.decodeFromString<EnvironmentOperationResult>(
                """{"frame_type":"environment_context_scanned","canonicalWorkingDirectory":"/repo","files":[]}""",
            )
        }
        assertFailsWith<IllegalArgumentException> {
            EnvironmentControlJson.decodeFromString<EnvironmentOperationResult>(
                """{"frame_type":"environment_context_scanned","canonicalWorkingDirectory":null,"files":[],"workingDirectoryStatus":"Available"}""",
            )
        }
        assertFailsWith<IllegalArgumentException> {
            EnvironmentControlJson.decodeFromString<EnvironmentOperationResult>(
                """{"frame_type":"environment_context_scanned","canonicalWorkingDirectory":null,"files":[{"path":"/a/AGENTS.md","scope":"user","kind":"agents_md","content":"x"}],"workingDirectoryStatus":null}""",
            )
        }
        assertFailsWith<IllegalArgumentException> {
            EnvironmentControlJson.decodeFromString<EnvironmentOperationResult>(
                """{"frame_type":"environment_context_scanned","canonicalWorkingDirectory":"/repo/missing","files":[{"path":"/a/AGENTS.md","scope":"project","kind":"agents_md","content":"x"}],"workingDirectoryStatus":"MissingOrNotDirectory"}""",
            )
        }
    }

    @Test
    fun partialContextScanRoundTripsInsideCallResult() {
        val partial = EnvironmentControlFrame.CallResult(
            callId = ExecutionCallId("partial-context"),
            generation = ConnectionGeneration(1L),
            outcome = EnvironmentCallOutcome.Succeeded(
                EnvironmentOperationResult.EnvironmentContextScanned(
                    canonicalWorkingDirectory = "/repo/missing",
                    files = listOf(DiscoveredContextFile("/home/user/.agents/AGENTS.md", "user", "agents_md", "# Rules")),
                    workingDirectoryStatus = ContextWorkingDirectoryStatus.MissingOrNotDirectory,
                    truncated = true,
                ),
            ),
        )

        val wire = EnvironmentControlJson.encodeToString<EnvironmentControlFrame>(partial)
        val result = fields(wire).getValue("outcome").jsonObject.getValue("result").jsonObject
        assertEquals(JsonPrimitive("MissingOrNotDirectory"), result["workingDirectoryStatus"])
        assertEquals(partial, EnvironmentControlJson.decodeFromString<EnvironmentControlFrame>(wire))
    }

    @Test
    fun descriptorRoundTripsAndUnknownKeysFail() {
        val descriptor = EnvironmentDescriptor(
            environmentId = EnvironmentId("env-win-01"),
            displayName = "Windows Workstation",
            osPlatform = OsPlatform.Windows,
            hostname = "WIN-DEV",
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

    @Test
    fun probeShellsAndAgentHelloShellFieldsRoundTripThroughJson() {
        val discovered = listOf(
            AutoDetectedShell(
                name = "bash",
                kind = ShellKind.Bash,
                executable = "/bin/bash",
                version = "5.2.26",
            ),
            AutoDetectedShell(
                name = "python",
                kind = ShellKind.Python,
                executable = "/usr/bin/python3",
                args = listOf("-u"),
                version = "3.12.3",
            ),
        )
        val hello = EnvironmentControlFrame.AgentHello(
            protocolVersion = "0.17.0",
            expectedBackendInstanceId = BackendInstanceId("backend-prod-1"),
            environmentId = EnvironmentId("env-linux-shells"),
            displayName = "Workstation",
            osPlatform = OsPlatform.Linux,
            hostname = "workstation.local",
            kodexHome = "/home/workstation/.kodex",
            discoveredShells = discovered,
            hostDefaultShell = "bash",
        )
        val helloWire = EnvironmentControlJson.encodeToString<EnvironmentControlFrame>(hello)
        assertEquals(hello, EnvironmentControlJson.decodeFromString<EnvironmentControlFrame>(helloWire))
        assertFalse("\"capabilities\"" in helloWire)

        val minimalHelloWire =
            """{"frame_type":"agent_hello","protocolVersion":"0.17.0","expectedBackendInstanceId":"backend-prod-1","environmentId":"env-linux-shells","displayName":"Workstation","osPlatform":"Linux","hostname":"workstation.local","kodexHome":"/home/workstation/.kodex"}"""
        val decodedMinimal = EnvironmentControlJson.decodeFromString<EnvironmentControlFrame>(minimalHelloWire)
            as EnvironmentControlFrame.AgentHello
        assertEquals(emptyList(), decodedMinimal.discoveredShells)
        assertEquals(null, decodedMinimal.hostDefaultShell)
        assertFailsWith<SerializationException> {
            EnvironmentControlJson.decodeFromString<EnvironmentControlFrame>(
                minimalHelloWire.replace(
                    "\"kodexHome\"",
                    "\"capabilities\":{\"maxFrameBytes\":16777216,\"maxConcurrentCalls\":32},\"kodexHome\"",
                ),
            )
        }
        assertFailsWith<SerializationException> {
            EnvironmentControlJson.decodeFromString<EnvironmentControlFrame>(
                minimalHelloWire.replace("\"protocolVersion\":\"0.17.0\"", "\"protocolVersion\":5"),
            )
        }
        assertFailsWith<SerializationException> {
            EnvironmentControlJson.decodeFromString<EnvironmentControlFrame>(
                minimalHelloWire.substringBefore(",\"kodexHome\"") + "}",
            )
        }

        val probeOp: EnvironmentOperation = EnvironmentOperation.ProbeShells
        val probeWire = EnvironmentControlJson.encodeToString(probeOp)
        assertEquals(JsonPrimitive("probe_shells"), fields(probeWire)["frame_type"])
        assertEquals(probeOp, EnvironmentControlJson.decodeFromString<EnvironmentOperation>(probeWire))

        val probeResult: EnvironmentOperationResult = EnvironmentOperationResult.ShellsProbed(
            discoveredShells = discovered,
            hostDefaultShell = "bash",
        )
        val resultWire = EnvironmentControlJson.encodeToString(probeResult)
        assertEquals(JsonPrimitive("shells_probed"), fields(resultWire)["frame_type"])
        assertEquals(probeResult, EnvironmentControlJson.decodeFromString<EnvironmentOperationResult>(resultWire))
    }

    @Test
    fun terminalHttpReportPayloadsRoundTripThroughJson() {
        val req = TerminalReportRequest(
            offset = 1024uL,
            dataBase64 = "aGVsbG8K",
            exitCode = 0,
        )
        assertEquals(req, EnvironmentControlJson.decodeFromString<TerminalReportRequest>(EnvironmentControlJson.encodeToString(req)))

        assertEquals("X-Kodex-Terminal-Offset", TerminalReportOffsetHeader)
        assertEquals("X-Kodex-Terminal-Exit-Code", TerminalReportExitCodeHeader)
    }

    @Test
    fun acpLocalProbeRoundTripsAndRejectsInvalidArguments() {
        assertEquals(64, AcpStreamCreditWindowChunks)
        assertEquals(25_000L, MaxAcpLocalProbeTimeoutMillis)
        val probe = EnvironmentControlFrame.AcpLocalProbe(
            generation = ConnectionGeneration(2L),
            probeId = "probe-1",
            command = "agy",
            args = listOf("--secret", "token-value"),
            cwd = "/tmp",
        )
        assertFalse("token-value" in probe.toString())
        val wire = EnvironmentControlJson.encodeToString<EnvironmentControlFrame>(probe)
        val encoded = fields(wire)
        assertEquals(JsonPrimitive("acp_local_probe"), encoded["frame_type"])
        assertEquals(probe, EnvironmentControlJson.decodeFromString<EnvironmentControlFrame>(wire))

        val failed = EnvironmentControlFrame.AcpLocalProbeResult(
            generation = ConnectionGeneration(2L),
            probeId = "probe-1",
            outcome = AcpLocalProbeOutcome.Failed("init", "secret-diagnostic", retryable = false),
        )
        assertFalse("secret-diagnostic" in failed.toString())
        val failedWire = EnvironmentControlJson.encodeToString<EnvironmentControlFrame>(failed)
        assertEquals(failed, EnvironmentControlJson.decodeFromString<EnvironmentControlFrame>(failedWire))

        assertFailsWith<IllegalArgumentException> {
            EnvironmentControlFrame.AcpLocalProbe(ConnectionGeneration(1L), " ", "agy", cwd = "/tmp")
        }
        assertFailsWith<IllegalArgumentException> {
            EnvironmentControlFrame.AcpLocalProbe(ConnectionGeneration(1L), "p1", "agy", args = listOf("a\u0000b"), cwd = "/tmp")
        }
        assertFailsWith<IllegalArgumentException> {
            EnvironmentControlFrame.AcpLocalProbe(ConnectionGeneration(1L), "p1", "agy", cwd = "/tmp", timeoutMillis = 25_001L)
        }
    }

    @Test
    fun legacyAcpFramesJsonIsRejected() {
        for (legacy in listOf(
            """{"frame_type":"acp_stream_chunk","generation":1,"bridgeId":"b1","dataBase64":"YWFh"}""",
            """{"frame_type":"acp_bridge_open","generation":1,"bridgeId":"b1","command":"agy"}""",
            """{"frame_type":"acp_bridge_ack","generation":1,"bridgeId":"b1","ackedChunks":1}""",
        )) {
            assertFailsWith<SerializationException> {
                EnvironmentControlJson.decodeFromString<EnvironmentControlFrame>(legacy)
            }
        }
    }
}
