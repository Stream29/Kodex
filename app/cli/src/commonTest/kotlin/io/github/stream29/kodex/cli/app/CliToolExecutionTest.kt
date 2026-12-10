@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.cli.app

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessError
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.app.faketest.FakeDaemonId
import io.github.stream29.kodex.app.faketest.fakeDefaultBackendSettings
import io.github.stream29.kodex.app.faketest.fakeDeleteTestDirectory
import io.github.stream29.kodex.app.faketest.withFakeBackendServices
import io.github.stream29.kodex.cli.rpc.RpcServices
import io.github.stream29.kodex.env.protocol.EnvironmentCapabilities
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.mcp.contract.McpAuthenticationState
import io.github.stream29.kodex.mcp.contract.McpCatalogTool
import io.github.stream29.kodex.mcp.contract.McpClientFailureReason
import io.github.stream29.kodex.mcp.contract.McpClientState
import io.github.stream29.kodex.mcp.contract.McpManagedServerState
import io.github.stream29.kodex.mcp.contract.McpTransportKind
import io.github.stream29.kodex.openai.CallToolResult
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.RequestUserInputMode
import io.github.stream29.kodex.openai.SearchCommands
import io.github.stream29.kodex.openai.SearchResponse
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.rpc.client.RestoringRpcClient
import io.github.stream29.kodex.rpc.contract.GlobalRpc
import io.github.stream29.kodex.rpc.contract.AgentRuntimeRpc
import io.github.stream29.kodex.rpc.contract.http.AgentBusiness
import io.github.stream29.kodex.rpc.contract.http.FrontendBusiness
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.inmemory.withInMemoryRpc
import io.github.stream29.kodex.rpc.models.AgentSqlError
import io.github.stream29.kodex.rpc.models.AgentSqlQueryResult
import io.github.stream29.kodex.rpc.models.AgentSqlResultJson
import io.github.stream29.kodex.rpc.models.BackendSettings
import io.github.stream29.kodex.rpc.models.EnvironmentConnectCommand as RpcEnvironmentConnectCommand
import io.github.stream29.kodex.rpc.models.EnvironmentConnectRequest
import io.github.stream29.kodex.rpc.models.GeneratedImagePayload
import io.github.stream29.kodex.rpc.models.GeneratedImageArtifact
import io.github.stream29.kodex.rpc.models.ImageGenToolArguments
import io.github.stream29.kodex.rpc.models.SessionSpawnRequest
import io.github.stream29.kodex.rpc.models.SessionSpawnRejection
import io.github.stream29.kodex.rpc.models.SessionSpawnResult
import io.github.stream29.kodex.rpc.models.SessionSpawnSource
import io.github.stream29.kodex.rpc.models.SubagentSpawnRequest
import io.github.stream29.kodex.rpc.models.SubagentSpawnRejection
import io.github.stream29.kodex.rpc.models.SubagentSpawnResult
import io.github.stream29.kodex.rpc.models.SubagentSpawnStage
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.tool.unifiedexec.KodexAgentIdEnvironmentVariable
import io.github.stream29.kodex.tool.unifiedexec.KodexHomeEnvironmentVariable
import io.github.stream29.kodex.tool.unifiedexec.KodexInvocationIdEnvironmentVariable
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import kotlin.random.Random
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.Path
import kotlinx.io.files.SystemTemporaryDirectory
import kotlinx.rpc.registerService
import kotlinx.schema.json.ObjectPropertyDefinition
import kotlinx.schema.json.StringPropertyDefinition
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.int

val cliToolExecutionTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("session spawn resolves an explicit workspace and leaves omitted overrides to the backend") {
        val home = Path(SystemTemporaryDirectory, "kodex-cli-environment-${Random.nextLong().toULong()}")
        withFakeBackendServices(home = home) { backend ->
            fun daemon(id: String, name: String, status: EnvironmentStatus) = EnvironmentDescriptor(
                environmentId = EnvironmentId(id), displayName = name, osPlatform = OsPlatform.Linux,
                hostname = "host-$id", capabilities = EnvironmentCapabilities(), status = status,
            )
            val alice = daemon("id-alice-secret", "Alice", EnvironmentStatus.Online)
            val bob = daemon("id-bob-secret", "Bob", EnvironmentStatus.Online)
            val win = daemon("id-win-secret", "win11", EnvironmentStatus.Online)
            var inventory = listOf(alice.copy(status = EnvironmentStatus.Offline), bob.copy(status = EnvironmentStatus.Revoked))
            var inventoryReads = 0
            var settingsReads = 0
            val responses = AgentProviderSelection.Responses(
                providerId = "default-provider", model = OpenAiModelId("default-model"),
                reasoningEffort = ReasoningEffort.High, serviceTier = ServiceTier.Fast,
            )
            val acp = AgentProviderConfig.Acp("default-acp", mapOf("mode" to "old", "profile-only" to "keep"))
            var defaults = fakeDefaultBackendSettings().newSession.copy(
                defaultEnvironmentId = win.environmentId.value, providerConfig = responses,
            )
            val requests = mutableListOf<SessionSpawnRequest>()
            var reply: SessionSpawnResult = SessionSpawnResult.Created(AgentId(42), "fixture-invocation")
            val global = object : GlobalRpc by backend.global {
                override suspend fun getEnvironments(): List<EnvironmentDescriptor> {
                    inventoryReads++
                    return inventory
                }

                override suspend fun getSettings(): BackendSettings {
                    settingsReads++
                    return backend.global.getSettings().copy(newSession = defaults)
                }

                override suspend fun spawnSession(request: SessionSpawnRequest): SessionSpawnResult {
                    requests += request
                    return reply
                }
            }
            withInMemoryRpc(registerServices = { registerService(GlobalRpc::class) { global } }) { raw ->
                val services = RpcServices(RestoringRpcClient(raw)).asFrontendBusiness()
                suspend fun spawn(
                    vararg args: String,
                    expectedExit: Int = 0,
                    env: Map<String, String> = emptyMap(),
                ): CliOperationEnvelope {
                    val lines = mutableListOf<String>()
                    val exit = dispatchCliWithToolRpc(
                        arguments = listOf("session", "spawn") + args,
                        output = { value, error -> assertFalse(error); lines += value },
                        env = env::get,
                        resolveBackend = { CloudBackendConfig("https://cloud.example.com/kodex", "fixture-backend-token") },
                        openServices = { _, use -> use(services) },
                    ) { leaf, invoke -> invoke(assertIs<SessionSpawnCommand>(leaf)) }
                    assertEquals(expectedExit, exit, lines.toString())
                    assertFalse("fixture-backend-token" in lines.single())
                    return CliToolJson.decodeFromString(CliOperationEnvelope.serializer(), lines.single())
                }

                assertTrue(spawn().ok)
                assertEquals(SessionSpawnRequest(), requests.single())
                assertEquals(0, inventoryReads)
                assertEquals(0, settingsReads)
                requests.clear()

                // Ambiguity checks before availability: duplicate display name rejects even when only one is online.
                inventory = listOf(alice, alice.copy(environmentId = EnvironmentId("id-alice-offline"), status = EnvironmentStatus.Offline))
                val ambiguous = checkNotNull(spawn("--cwd", "Alice:/repo", expectedExit = 1).error)
                assertEquals("ambiguous_environment", ambiguous.code)
                assertTrue(requests.isEmpty())

                // Tombstone (revoked with displayName == environmentId) never matches by ID.
                inventory = listOf(
                    alice.copy(environmentId = EnvironmentId("tombstone-id"), displayName = "tombstone-id", status = EnvironmentStatus.Revoked),
                    bob.copy(status = EnvironmentStatus.Offline),
                    win,
                )
                assertEquals("unknown_environment", spawn("--cwd", "tombstone-id:/repo", expectedExit = 1).error?.code)
                assertEquals("unknown_environment", spawn("--cwd", "id-win-secret:/repo", expectedExit = 1).error?.code)
                assertEquals("unknown_environment", spawn("--cwd", "host-id-win-secret:/repo", expectedExit = 1).error?.code)
                assertEquals("environment_offline", spawn("--cwd", "Bob:/repo", expectedExit = 1).error?.code)
                assertTrue(requests.isEmpty())

                val caller = mapOf(KodexAgentIdEnvironmentVariable to "21", KodexInvocationIdEnvironmentVariable to "calling-owner")
                val missingInvocation = checkNotNull(spawn(
                    expectedExit = 1, env = mapOf(KodexAgentIdEnvironmentVariable to "21"),
                ).error)
                assertEquals("invalid_source", missingInvocation.code)
                assertContains(missingInvocation.message, "KODEX_INVOCATION_ID is missing or blank")
                assertContains(missingInvocation.message, "Report the broken invocation context")
                assertTrue(requests.isEmpty())
                val source = SessionSpawnSource(AgentId(21), "calling-owner")
                assertTrue(spawn("--cwd", "win11:C:\\repo with space:v1 ", env = caller).ok)
                assertEquals(SessionSpawnRequest(cwd = AgentCwd("id-win-secret", "C:\\repo with space:v1 "), source = source), requests.last())
                assertEquals(0, settingsReads)

                val shortName = daemon("one-letter-id", "x", EnvironmentStatus.Online)
                inventory = listOf(win, alice, shortName)
                assertTrue(spawn("--cwd", "x:/repo").ok)
                assertEquals(AgentCwd(shortName.environmentId.value, "/repo"), requests.last().cwd)
                val readsBeforeBarePath = inventoryReads
                assertTrue(spawn("--cwd", "./work").ok)
                assertEquals(AgentCwd("id-win-secret", "./work"), requests.last().cwd)
                assertEquals(readsBeforeBarePath, inventoryReads, "A configured default environment needs no inventory scan for a plain path.")
                assertTrue(spawn("--cwd", "C:\\default work").ok)
                assertEquals(AgentCwd("id-win-secret", "C:\\default work"), requests.last().cwd)
                assertEquals(readsBeforeBarePath + 1, inventoryReads, "Check if the drive letter names a registered environment.")

                assertTrue(spawn("--model", "override-model").ok)
                assertEquals(responses.copy(providerId = null, model = OpenAiModelId("override-model")), requests.last().providerConfig)
                assertNull(requests.last().cwd)

                defaults = defaults.copy(providerConfig = acp)
                assertTrue(spawn("--acp-config", "mode=review").ok)
                assertEquals(acp.copy(configOverrides = acp.configOverrides + ("mode" to "review")), requests.last().providerConfig)
                assertTrue(spawn("--acp-client", "acp-claude", "--acp-config", "mode=review", "--acp-config", "model=v2").ok)
                assertEquals(AgentProviderConfig.Acp("acp-claude", mapOf("mode" to "review", "model" to "v2")), requests.last().providerConfig)

                val readsBeforeCaller = inventoryReads
                assertTrue(spawn(env = caller).ok)
                assertEquals(SessionSpawnRequest(source = source), requests.last())
                assertEquals(readsBeforeCaller, inventoryReads, "Inherited target without --cwd must not probe operator inventory.")

                for ((reason, code) in listOf(
                    SessionSpawnRejection.EnvironmentRequired to "environment_required",
                    SessionSpawnRejection.UnknownEnvironment to "unknown_environment",
                    SessionSpawnRejection.EnvironmentOffline to "environment_offline",
                    SessionSpawnRejection.EnvironmentRevoked to "environment_revoked",
                    SessionSpawnRejection.InvalidSource to "invalid_source",
                )) {
                    reply = SessionSpawnResult.Rejected(reason)
                    val rejected = checkNotNull(spawn("--cwd", "win11:/work", expectedExit = 1, env = caller).error)
                    assertEquals(code, rejected.code)
                    assertEquals("create", rejected.phase)
                    assertEquals(CliOperationOutcome.Rejected, rejected.outcome)
                    assertFalse("--env-id" in rejected.message)
                }
            }
        }
    }

    test("agent spawn transports the caller, persists a child, and distinguishes a known partial result") {
        val root = Path(SystemTemporaryDirectory, "kodex-cli-subagent-${Random.nextLong().toULong()}")
        val fs = SystemCoroutineFileSystem
        try {
            fs.createDirectories(root)
            withFakeBackendServices(
                home = root,
                response = { awaitCancellation() },
            ) { backend ->
                val callerProvider = AgentProviderSelection.Responses(
                    providerId = "caller-provider", model = OpenAiModelId("caller-model"),
                    reasoningEffort = ReasoningEffort.High, serviceTier = ServiceTier.Fast,
                )
                val response = backend.global.spawnSession(SessionSpawnRequest(
                    cwd = AgentCwd(FakeDaemonId, root.toString()), providerConfig = callerProvider,
                ))
                val created = assertIs<SessionSpawnResult.Created>(response, response.toString())
                val recordedSubagentRequests = mutableListOf<SubagentSpawnRequest>()
                val runtime = object : AgentRuntimeRpc by backend.runtime {
                    override suspend fun spawnSubagent(request: SubagentSpawnRequest): SubagentSpawnResult {
                        recordedSubagentRequests += request
                        assertEquals("CLI child", request.name)
                        val answer = backend.runtime.spawnSubagent(request)
                        // Simulate a known partial reply at the transport boundary, on a real allocated ID.
                        if (request.message != "partial fixture" || answer !is SubagentSpawnResult.Created) return answer
                        return SubagentSpawnResult.Partial(answer.rootAgentId, answer.parentAgentId, answer.agentId, SubagentSpawnStage.Submit)
                    }
                }
                withInMemoryRpc(registerServices = {
                    registerService(GlobalRpc::class) { backend.global }
                    registerService(AgentRuntimeRpc::class) { runtime }
                }) { raw ->
                    val services = RpcServices(RestoringRpcClient(raw)).asFrontendBusiness()
                    suspend fun spawn(
                        text: String,
                        invocation: String?,
                        expectedExit: Int,
                        extraArgs: List<String> = emptyList(),
                    ): CliOperationEnvelope {
                        val lines = mutableListOf<String>()
                        val exit = dispatchCli(
                            listOf("agent", "spawn", "--name", "CLI child") + extraArgs + "--stdin",
                            { diagnostic, _ -> error(diagnostic) },
                        ) {
                            executeCliToolCommand(assertIs<KodexToolLeafCommand>(it), services, env = { name ->
                                when (name) {
                                    KodexAgentIdEnvironmentVariable -> created.rootAgentId.toString()
                                    KodexInvocationIdEnvironmentVariable -> invocation
                                    else -> null
                                }
                            }, readStdin = { text }, writeStdout = lines::add)
                        }
                        assertEquals(expectedExit, exit, lines.toString())
                        return CliToolJson.decodeFromString(CliOperationEnvelope.serializer(), lines.single())
                    }
                    for (invocation in listOf(null, "")) {
                        val missingInvocation = checkNotNull(spawn("task", invocation, 1).error)
                        assertEquals("invalid_source", missingInvocation.code)
                        assertContains(missingInvocation.message, "KODEX_INVOCATION_ID is missing or blank")
                        assertContains(missingInvocation.message, "Report the broken invocation context")
                    }
                    assertTrue(recordedSubagentRequests.isEmpty())
                    assertEquals("invalid_source", spawn("task", "stale", 1).error?.code)
                    val receipt = checkNotNull(spawn("valid fixture", created.invocationId, 0).result).jsonObject
                    assertEquals(created.rootAgentId.value, receipt.getValue("root_agent_id").jsonPrimitive.int)
                    assertEquals(created.rootAgentId.value, receipt.getValue("parent_agent_id").jsonPrimitive.int)
                    val id = AgentId(receipt.getValue("agent_id").jsonPrimitive.int)
                    assertTrue(id != created.rootAgentId)
                    withTimeout(10_000) { backend.runtime.getRunningTurnFlow(id).first { it } }
                    assertNull(recordedSubagentRequests.last().providerConfig)
                    assertNull(recordedSubagentRequests.last().cwd)
                    assertNull(recordedSubagentRequests.last().requestUserInputMode)
                    assertTrue(spawn(
                        "model override", created.invocationId, 0,
                        listOf("--model", "child-model", "--cwd", "./relative:work", "--request-user-input-mode", "no_question"),
                    ).ok)
                    assertEquals(
                        callerProvider.copy(providerId = null, model = OpenAiModelId("child-model")),
                        recordedSubagentRequests.last().providerConfig,
                    )
                    assertEquals(AgentCwd(FakeDaemonId, "./relative:work"), recordedSubagentRequests.last().cwd)
                    assertEquals(RequestUserInputMode.NoQuestion, recordedSubagentRequests.last().requestUserInputMode)
                    assertTrue(
                        spawn(
                            "acp override",
                            created.invocationId,
                            0,
                            listOf("--acp-client", "acp-worker", "--acp-config", "mode=fast", "--request-user-input-mode", "ask_user"),
                        ).ok,
                    )
                    assertEquals(AgentProviderConfig.Acp("acp-worker", mapOf("mode" to "fast")), recordedSubagentRequests.last().providerConfig)
                    assertEquals(RequestUserInputMode.AskUser, recordedSubagentRequests.last().requestUserInputMode)
                    val partial = checkNotNull(spawn("partial fixture", created.invocationId, 1).error)
                    assertEquals("subagent_partial", partial.code)
                    assertEquals("submit", partial.phase)
                    assertEquals(created.rootAgentId, partial.rootAgentId)
                    assertEquals(created.rootAgentId, partial.parentAgentId)
                    assertTrue(checkNotNull(partial.agentId) > id)
                }
            }
        } finally {
            suspend fun delete(path: Path) {
                val metadata = fs.metadataOrNull(path) ?: return
                if (metadata.isDirectory) fs.list(path).forEach { delete(it) }
                fs.delete(path, mustExist = false)
            }
            delete(root)
        }
    }

    test("agent complete verifies its implicit caller and does not use caller context for an explicit target") {
        val root = Path(SystemTemporaryDirectory, "kodex-cli-complete-${Random.nextLong().toULong()}")
        val fs = SystemCoroutineFileSystem
        try {
            fs.createDirectories(root)
            withFakeBackendServices(
                home = root,
            ) { backend ->
                suspend fun newSession() = assertIs<SessionSpawnResult.Created>(
                    backend.global.spawnSession(
                        SessionSpawnRequest(cwd = AgentCwd(FakeDaemonId, root.toString())),
                    ),
                )
                val caller = newSession()
                val other = newSession()
                withInMemoryRpc(registerServices = { registerService(AgentRuntimeRpc::class) { backend.runtime } }) { raw ->
                    val services = RpcServices(RestoringRpcClient(raw)).asFrontendBusiness()
                    suspend fun complete(invocation: String?, expectedExit: Int, explicit: AgentId? = null): CliOperationEnvelope {
                        val args = listOf("agent", "complete") + (explicit?.let { listOf("--agent", it.toString()) } ?: emptyList())
                        val lines = mutableListOf<String>()
                        val exit = dispatchCli(args, { diagnostic, _ -> error(diagnostic) }) {
                            executeCliToolCommand(assertIs<KodexToolLeafCommand>(it), services, env = { name ->
                                when (name) {
                                    KodexAgentIdEnvironmentVariable -> invocation?.let { caller.rootAgentId.toString() }
                                    KodexInvocationIdEnvironmentVariable -> invocation
                                    else -> null
                                }
                            }, writeStdout = lines::add)
                        }
                        assertEquals(expectedExit, exit, lines.toString())
                        return CliToolJson.decodeFromString(CliOperationEnvelope.serializer(), lines.single())
                    }
                    assertEquals("invalid_source", complete(null, 1).error?.code)
                    assertEquals("invalid_source", complete("stale", 1).error?.code)
                    assertEquals(2, backend.global.getSessionCatalog(false).size)
                    assertEquals(other.rootAgentId.value, checkNotNull(complete("stale", 0, other.rootAgentId).result)
                        .jsonObject.getValue("agent_id").jsonPrimitive.int)
                    assertEquals(listOf(caller.rootAgentId), backend.global.getSessionCatalog(false).map { it.rootAgentId })
                    assertEquals("true", checkNotNull(complete(caller.invocationId, 0).result)
                        .jsonObject.getValue("completed").jsonPrimitive.content)
                    assertTrue(backend.global.getSessionCatalog(false).isEmpty())
                }
            }
        } finally {
            suspend fun delete(path: Path) {
                val metadata = fs.metadataOrNull(path) ?: return
                if (metadata.isDirectory) fs.list(path).forEach { delete(it) }
                fs.delete(path, mustExist = false)
            }
            delete(root)
        }
    }

    test("spawn preserves raw text, keeps accepted turns alive, and reports a known id on lost submit reply") {
        val root = Path(SystemTemporaryDirectory, "kodex-cli-spawn-${Random.nextLong().toULong()}")
        var loseSubmitReply = false
        var submits = 0
        val fs = SystemCoroutineFileSystem
        try {
            withFakeBackendServices(
                home = root,
                response = { awaitCancellation() },
            ) { backend ->
                val runtime = object : AgentRuntimeRpc by backend.runtime {
                    override suspend fun submitControl(
                        agentId: AgentId,
                        command: TurnControl,
                        expectedInvocationId: String?,
                    ): ControlAdmission {
                        if (command is TurnControl.Steer) submits++
                        val admitted = backend.runtime.submitControl(agentId, command, expectedInvocationId)
                        if (loseSubmitReply && command is TurnControl.Steer) error("Fixture reply lost")
                        return admitted
                    }
                }
                suspend fun cli(args: List<String>, stdin: String, expectedExit: Int): CliOperationEnvelope {
                    val lines = mutableListOf<String>()
                    withInMemoryRpc(registerServices = {
                        registerService(GlobalRpc::class) { backend.global }
                        registerService(AgentRuntimeRpc::class) { runtime }
                    }) { raw ->
                        val services = RpcServices(RestoringRpcClient(raw)).asFrontendBusiness()
                        val exit = dispatchCli(args, { message, _ -> error(message) }) { leaf ->
                            executeCliToolCommand(assertIs<KodexToolLeafCommand>(leaf), services,
                                env = { null }, readStdin = { stdin }, writeStdout = lines::add)
                        }
                        assertEquals(expectedExit, exit, "${args.take(2)}: $lines")
                    }
                    assertFalse(lines.single().contains(stdin.takeIf(String::isNotEmpty) ?: "Fixture reply lost"))
                    return CliToolJson.decodeFromString(CliOperationEnvelope.serializer(), lines.single())
                }
                val spawnArgs = listOf("session", "spawn", "--cwd", "Fixture daemon:${root}")
                val created = cli(spawnArgs, "", 0)
                val id = AgentId(checkNotNull(created.result).jsonObject.getValue("root_agent_id").jsonPrimitive.int)
                assertEquals("false", created.result.jsonObject.getValue("submitted").jsonPrimitive.content)
                assertEquals(0, backend.runtime.getLatestIndex(id))
                assertFalse(cli(listOf("agent", "submit", "--agent", "$id", "--stdin"), "", 1).ok)
                val text = " \n  literal α\n"
                assertTrue(cli(listOf("agent", "submit", "--agent", "$id", "--stdin"), text, 0).ok)
                withTimeout(10_000) {
                    backend.runtime.getRunningTurnFlow(id).first { it }
                    backend.runtime.getLatestIndexFlow(id).first { index ->
                        val nonce = backend.runtime.getCacheNonce(id)
                        val items = backend.runtime.getLastCommitsIn(id, nonce, 0, index, setOf(AgentCommitType.UserMessage), 1)
                        (items.singleOrNull()?.commit as? StableUserMessage)?.content == listOf(ContentItem.InputText(text))
                    }
                }
                assertTrue(cli(listOf("agent", "stop", "--agent", "$id"), "", 0).ok)
                loseSubmitReply = true
                val unknown = cli(spawnArgs + "--stdin", "private text", 1)
                val error = checkNotNull(unknown.error)
                assertEquals(CliOperationOutcome.Unknown, error.outcome)
                assertEquals("submit", error.phase)
                assertEquals(checkNotNull(error.rootAgentId), error.agentId)
                assertTrue(backend.global.getSessionCatalog(true).any { it.rootAgentId == error.rootAgentId })
                assertEquals(2, submits, "Do not retry an unknown mutation.")

                val ask = backend.runtime.createAskUser(id, RequestUserInputArgs(
                    questions = listOf(RequestUserInputQuestion(id = "q", header = "Fixture", question = "Which value?")),
                ))
                val answer = CliToolJson.encodeToString(RequestUserInputResponse.serializer(),
                    RequestUserInputResponse(answers = mapOf("q" to RequestUserInputAnswer(listOf("private answer")))))
                val answerArgs = listOf("ask", "answer", "--agent", "$id", "${ask.askId}", "--stdin")
                assertTrue(cli(answerArgs, answer, 0).ok)
                assertEquals("already_answered", cli(answerArgs, answer, 1).error?.code)
                assertEquals("ask_not_found", cli(listOf("ask", "answer", "--agent", "$id", "999", "--stdin"), answer, 1).error?.code)

                val target = checkNotNull(error.agentId)
                val rename = cli(listOf("session", "rename", "--agent", "$target", "--name", " first title "), "", 0)
                assertTrue(rename.ok)
                val renameResult = checkNotNull(rename.result).jsonObject
                assertEquals("first title", renameResult.getValue("name").jsonPrimitive.content)
                assertFalse("thread_name" in renameResult)
                assertFalse("threadName" in renameResult)
                val renamed = cli(listOf("agent", "status", "--agent", "$target"), "", 0).result?.jsonObject
                assertEquals("first title", renamed?.get("name")?.jsonPrimitive?.content)
                assertEquals(root.toString(), renamed?.get("cwd")?.jsonPrimitive?.content)
                fun CliOperationEnvelope.result(key: String): String? = result?.jsonObject?.get(key)?.jsonPrimitive?.content
                assertTrue(cli(listOf("session", "archive", "--agent", "$target"), "", 0).ok)
                val archived = backend.global.getSessionCatalog(true).single { it.rootAgentId == target }
                assertTrue(archived.archived)
                assertEquals("first title", archived.name)
                assertTrue(cli(listOf("session", "unarchive", "--agent", "$target"), "", 0).ok)
                assertFalse(backend.global.getSessionCatalog(true).single { it.rootAgentId == target }.archived)
                assertTrue(cli(listOf("agent", "stop", "--agent", "$target"), "", 0).ok)
                backend.runtime.getRunningTurnFlow(target).first { !it }
                val index = backend.runtime.getLatestIndex(target)
                assertEquals(index.toString(), cli(listOf("agent", "clear-pending", "--agent", "$target"), "", 0).result("latest_index"))
                val forked = cli(listOf("agent", "fork", "--agent", "$target"), "", 0)
                val fork = AgentId(forked.result("root_agent_id")!!.toInt())
                assertTrue(fork != target && backend.global.getSessionCatalog(true).any { it.rootAgentId == fork })
                assertEquals("true", cli(listOf("session", "delete", "--agent", "$fork"), "", 0).result("deleted"))
                assertEquals("false", cli(listOf("session", "delete", "--agent", "$fork"), "", 0).result("deleted"))
                assertTrue(backend.global.getSessionCatalog(true).any { it.rootAgentId == target })
                val sqlOutput = mutableListOf<String>()
                withInMemoryRpc(registerServices = {
                    registerService(GlobalRpc::class) {
                        object : GlobalRpc by backend.global {
                            override suspend fun queryAgentSql(sql: String): AgentSqlQueryResult = error("Fixture SQL diagnostic")
                        }
                    }
                }) { raw ->
                    val exit = dispatchCli(listOf("agent", "sql", "--stdin"), { message, _ -> error(message) }) { leaf ->
                        executeCliToolCommand(assertIs<KodexToolLeafCommand>(leaf), RpcServices(RestoringRpcClient(raw)).asFrontendBusiness(),
                            readStdin = { "SELECT 1" }, writeStdout = sqlOutput::add)
                    }
                    assertEquals(1, exit)
                }
                val output = sqlOutput.single()
                assertEquals(AgentSqlError.UNAVAILABLE, AgentSqlResultJson.decodeFromString(AgentSqlQueryResult.serializer(), output).error?.code)
                assertFalse(output.contains("Fixture SQL diagnostic"))
            }
        } finally {
            suspend fun delete(path: Path) {
                val metadata = fs.metadataOrNull(path) ?: return
                if (metadata.isDirectory) fs.list(path).forEach { delete(it) }
                fs.delete(path, mustExist = false)
            }
            delete(root)
        }
    }
    test("Session queries print one sanitized failure receipt even before the RPC opens") {
        val replies = mutableListOf<String>()
        val exit = dispatchCliWithToolRpc(
            arguments = listOf("agent", "status", "--agent", "7"),
            output = { value, error -> assertFalse(error); replies += value },
            env = { null },
            resolveBackend = { error("fixture-only upstream details") },
            openServices = { _, _ -> error("Must not open a failed discovery") },
        ) { leaf, invoke -> invoke(assertIs<KodexToolLeafCommand>(leaf)) }
        assertEquals(1, exit)
        val output = replies.single()
        assertFalse("fixture-only" in output)
        val envelope = CliToolJson.decodeFromString(CliOperationEnvelope.serializer(), output)
        assertFalse(envelope.ok)
        assertEquals("connect", envelope.error?.phase)
        assertEquals(AgentId(7), envelope.error?.agentId)
    }
    test("resolveCloudBackendConfig combines CLI flags with KODEX_BACKEND_URL and KODEX_BACKEND_TOKEN") {
        val isolatedHome = Path(SystemTemporaryDirectory, "kodex-cli-env-test-${Random.nextLong().toULong()}")
        val fromEnv = resolveCloudBackendConfig(
            target = null,
            env = { name ->
                when (name) {
                    KodexBackendUrlEnvironmentVariable -> "https://cloud.example.com/"
                    KodexBackendTokenEnvironmentVariable -> "env-secret-token"
                    else -> null
                }
            },
            defaultHome = { isolatedHome },
        )
        assertEquals("https://cloud.example.com", fromEnv.backendUrl)
        assertEquals("env-secret-token", fromEnv.token)

        val overridden = resolveCloudBackendConfig(
            target = CliBackendTarget(backendUrl = "http://127.0.0.1:8080/base/", token = "flag-token"),
            env = { name ->
                when (name) {
                    KodexBackendUrlEnvironmentVariable -> "https://ignored.example.com"
                    KodexBackendTokenEnvironmentVariable -> "ignored-token"
                    else -> null
                }
            },
            defaultHome = { isolatedHome },
        )
        assertEquals("http://127.0.0.1:8080/base", overridden.backendUrl)
        assertEquals("flag-token", overridden.token)
    }

    test("dynamic MCP tool invocation reuses a single RPC connection across discovery and execution") {
        val config = CloudBackendConfig("https://kodex.example.test", "test-device-token")
        val root = Path(SystemTemporaryDirectory, "kodex-cli-single-conn-${Random.nextLong()}")
        try {
            withFakeBackendServices(
                home = root,
                models = emptyList(),
            ) { backend ->
                var opened = 0
                var closed = 0
                val published = McpCatalogTool(
                    serverName = "github",
                    serverInstructions = "GitHub MCP server.",
                    toolName = "echo_title",
                    description = "Echoes title.",
                    inputSchema = ObjectPropertyDefinition(
                        properties = mapOf("title" to StringPropertyDefinition(description = "Title")),
                        required = listOf("title"),
                    ),
                )
                withInMemoryRpc(backend::register) { baseRaw ->
                    val baseServices = RpcServices(RestoringRpcClient(baseRaw))
                    val customGlobal = object : GlobalRpc by baseServices.global {
                        override suspend fun getMcpServers(): List<McpManagedServerState> = listOf(
                            McpManagedServerState(
                                "github", McpTransportKind.StreamableHttp, true,
                                McpAuthenticationState.NotConfigured, McpClientState.Healthy, toolCount = 1,
                            ),
                        )
                        override suspend fun listMcpTools(): List<McpCatalogTool> = listOf(published)
                        override suspend fun callMcpTool(
                            serverName: String,
                            toolName: String,
                            arguments: JsonObject,
                        ): CallToolResult {
                            assertEquals("github", serverName)
                            assertEquals("echo_title", toolName)
                            return CallToolResult(
                                content = listOf(
                                    kotlinx.serialization.json.buildJsonObject {
                                        put("type", kotlinx.serialization.json.JsonPrimitive("text"))
                                        put("text", arguments.getValue("title"))
                                    },
                                ),
                            )
                        }
                    }
                    withInMemoryRpc(registerServices = {
                        registerService<GlobalRpc> { customGlobal }
                        registerService<io.github.stream29.kodex.rpc.contract.AgentRuntimeRpc> { baseServices.runtime }
                    }) { mcpRaw ->
                        val mcpServices = RpcServices(RestoringRpcClient(mcpRaw)).asFrontendBusiness()
                        val stdout = mutableListOf<String>()
                        val code = dispatchCliWithToolRpc(
                            arguments = listOf("github", "echo_title", "--json", """{"title":"one-connection"}"""),
                            output = { msg, _ -> error("Unexpected parser output: $msg") },
                            resolveBackend = { config },
                            openServices = { _, use ->
                                opened++
                                try {
                                    use(mcpServices)
                                } finally {
                                    closed++
                                }
                            },
                            executeTool = { toolLeaf, services ->
                                assertEquals(1, opened)
                                assertEquals(0, closed)
                                executeCliToolCommand(toolLeaf, services, writeStdout = stdout::add)
                            },
                        ) { leaf, invokeTool ->
                            invokeTool(assertIs<KodexToolLeafCommand>(leaf))
                        }
                        assertEquals(0, code)
                        assertEquals(1, opened)
                        assertEquals(1, closed)
                        val result = CliToolJson.decodeFromString(CallToolResult.serializer(), stdout.single())
                        assertEquals("one-connection", result.content.single().jsonObject.getValue("text").jsonPrimitive.content)

                        // Help also closes its single discovery connection deterministically.
                        var helpOpened = 0
                        var helpClosed = 0
                        val helpMessages = mutableListOf<String>()
                        val helpCode = dispatchCliWithToolRpc(
                            arguments = listOf("github", "--help"),
                            output = { msg, err ->
                                assertFalse(err)
                                helpMessages += msg
                            },
                            resolveBackend = { config },
                            openServices = { _, use ->
                                helpOpened++
                                try { use(mcpServices) } finally { helpClosed++ }
                            },
                        ) { _, _ ->
                            error("Help must not execute")
                        }
                        assertEquals(0, helpCode)
                        assertEquals(1, helpOpened)
                        assertEquals(1, helpClosed)
                        assertContains(helpMessages.single(), "echo_title")
                    }
                }
            }
        } finally {
            suspend fun removeTree(path: Path) {
                val meta = SystemCoroutineFileSystem.metadataOrNull(path) ?: return
                if (meta.isDirectory) SystemCoroutineFileSystem.list(path).forEach { removeTree(it) }
                SystemCoroutineFileSystem.delete(path, mustExist = false)
            }
            removeTree(root)
        }
    }

    test("tool list reads server snapshots without expanding tool catalogs") {
        val home = Path(SystemTemporaryDirectory, "kodex-cli-tool-list-${Random.nextLong()}")
        try {
            withFakeBackendServices(home = home) { backend ->
                val offline = McpManagedServerState(
                    serverName = "remote",
                    transport = McpTransportKind.Stdio,
                    enabled = true,
                    authentication = McpAuthenticationState.NotConfigured,
                    connection = McpClientState.Failed(McpClientFailureReason.EnvironmentOffline),
                    toolCount = 0,
                    description = " \n\t",
                    stdioEnvironmentId = "build-host",
                )
                val described = McpManagedServerState(
                    serverName = "docs",
                    transport = McpTransportKind.StreamableHttp,
                    enabled = true,
                    authentication = McpAuthenticationState.NotConfigured,
                    connection = McpClientState.Healthy,
                    toolCount = 2,
                    description = "Read documentation.\n\tSearch references.",
                )
                val global = object : GlobalRpc by backend.global {
                    override suspend fun getMcpServers(): List<McpManagedServerState> =
                        listOf(offline, described.copy(serverName = "event", description = "Reserved collision."), described)

                    override suspend fun listMcpTools(): List<McpCatalogTool> = error("Tool list must not fetch catalogs")
                }
                withInMemoryRpc(registerServices = { registerService<GlobalRpc> { global } }) { raw ->
                    val services = RpcServices(RestoringRpcClient(raw)).asFrontendBusiness()
                    val stdout = mutableListOf<String>()
                    assertEquals(0, dispatchCliWithToolRpc(
                        arguments = listOf("tool", "list"),
                        output = { message, error ->
                            assertFalse(error, message)
                            stdout += message
                        },
                        resolveBackend = { CloudBackendConfig("https://kodex.example.test", "fixture-token") },
                        openServices = { _, use -> use(services) },
                    ) { leaf, invokeTool -> invokeTool(assertIs<KodexToolLeafCommand>(leaf)) })
                    assertTrue(stdout.any { it.startsWith("kodex terminal list\t") })
                    assertTrue(stdout.any { it.startsWith("kodex event await\t") })
                    assertTrue(stdout.none { it.startsWith("kodex terminal await\t") || it.startsWith("kodex event\t") })
                    assertTrue(stdout.any { it.startsWith("kodex environment list\t") })
                    assertTrue(stdout.any { it.startsWith("kodex settings get\t") })
                    assertTrue(stdout.all { it.count { char -> char == '\t' } == 1 })
                    assertEquals(
                        listOf(
                            "kodex docs\tRead documentation. Search references.",
                            "kodex remote\tMCP server (environment offline; stdio environment 'build-host').",
                        ),
                        stdout.filter { it.startsWith("kodex docs") || it.startsWith("kodex remote") },
                    )
                    assertTrue(stdout.none { it.startsWith("kodex settings\t") })
                }
            }
        } finally {
            fakeDeleteTestDirectory(home)
        }
    }

    test("dynamic MCP dispatch waits through Initializing and Connecting and diagnoses terminal states") {
        val config = CloudBackendConfig("https://kodex.example.test", "test-device-token")
        val root = Path(SystemTemporaryDirectory, "kodex-cli-mcp-diag-${Random.nextLong()}")
        fun serverState(
            name: String,
            enabled: Boolean = true,
            connection: McpClientState? = McpClientState.Healthy,
            authentication: McpAuthenticationState = McpAuthenticationState.NotConfigured,
            toolCount: Int = 0,
        ): McpManagedServerState = McpManagedServerState(
            serverName = name,
            transport = McpTransportKind.Stdio,
            stdioEnvironmentId = "dev",
            enabled = enabled,
            authentication = authentication,
            connection = connection,
            toolCount = toolCount,
        )
        try {
            // 1. Backend ensure failure is surfaced directly rather than collapsing into extra arguments.
            val backendErrors = mutableListOf<String>()
            assertEquals(
                1,
                dispatchCliWithToolRpc(
                    arguments = listOf("chrome-devtools", "list_pages"),
                    output = { msg, err ->
                        assertTrue(err)
                        backendErrors += msg
                    },
                    resolveBackend = { error("Backend startup failed in test.") },
                    openServices = { _, _ -> error("Must not open RPC on resolve failure") },
                ) { _, _ -> error("Must not execute on resolve failure") },
            )
            assertContains(backendErrors.single(), "Backend startup failed in test.")
            assertFalse(backendErrors.single().contains("got unexpected extra arguments"))

            withFakeBackendServices(
                home = root,
                models = emptyList(),
            ) { backend ->
                withInMemoryRpc(backend::register) { baseRaw ->
                    val baseServices = RpcServices(RestoringRpcClient(baseRaw))
                    val publishedTool = McpCatalogTool(
                        serverName = "chrome-devtools",
                        serverInstructions = "Chrome DevTools MCP.",
                        toolName = "list_pages",
                        description = "List browser pages.",
                        inputSchema = ObjectPropertyDefinition(),
                    )
                    val serversFlow = MutableStateFlow(
                        listOf(
                            serverState("chrome-devtools", connection = McpClientState.Initializing),
                            serverState("disabled-srv", enabled = false, connection = null),
                            serverState("failed-srv", enabled = true, connection = McpClientState.Failed(McpClientFailureReason.Transport)),
                            serverState("offline-srv", connection = McpClientState.Failed(McpClientFailureReason.EnvironmentOffline), toolCount = 1),
                            serverState("unsupported-srv", connection = McpClientState.Failed(McpClientFailureReason.EnvironmentUnsupported), toolCount = 1),
                            serverState("oauth-srv", enabled = true, connection = McpClientState.AuthenticationBlocked, authentication = McpAuthenticationState.LoginRequired),
                            serverState("stuck-srv", enabled = true, connection = McpClientState.Connecting),
                            serverState("initializing-srv", connection = McpClientState.Initializing),
                            serverState("empty-srv", enabled = true, connection = McpClientState.Healthy, toolCount = 0),
                        ),
                    )
                    // Retained catalogs for terminal failures must not mask their diagnostics.
                    var publishedTools = listOf(
                        publishedTool.copy(serverName = "offline-srv"),
                        publishedTool.copy(serverName = "unsupported-srv"),
                    )
                    var flowSubscriptions = 0
                    var catalogReads = 0
                    val customGlobal = object : GlobalRpc by baseServices.global {
                        override suspend fun getMcpServers(): List<McpManagedServerState> = serversFlow.value
                        override fun getMcpServersFlow(): Flow<List<McpManagedServerState>> = flow {
                            flowSubscriptions++
                            emit(serversFlow.value)
                            if (serversFlow.value.any { it.serverName == "chrome-devtools" && it.connection == McpClientState.Initializing }) {
                                emit(serversFlow.value.map {
                                    if (it.serverName == "chrome-devtools") it.copy(connection = McpClientState.Connecting) else it
                                })
                                publishedTools = publishedTools + publishedTool
                                serversFlow.value = serversFlow.value.map {
                                    if (it.serverName == "chrome-devtools") it.copy(connection = McpClientState.Healthy, toolCount = 1) else it
                                }
                            }
                            serversFlow.collect { emit(it) }
                        }
                        override suspend fun listMcpTools(): List<McpCatalogTool> {
                            catalogReads++
                            return publishedTools
                        }
                        override suspend fun callMcpTool(
                            serverName: String,
                            toolName: String,
                            arguments: JsonObject,
                        ): CallToolResult = CallToolResult(
                            content = listOf(
                                kotlinx.serialization.json.buildJsonObject {
                                    put("type", kotlinx.serialization.json.JsonPrimitive("text"))
                                    put("text", kotlinx.serialization.json.JsonPrimitive("pages-ok"))
                                },
                            ),
                        )
                    }
                    withInMemoryRpc(registerServices = {
                        registerService<GlobalRpc> { customGlobal }
                        registerService<AgentRuntimeRpc> { baseServices.runtime }
                    }) { mcpRaw ->
                        val mcpServices = RpcServices(RestoringRpcClient(mcpRaw)).asFrontendBusiness()

                        suspend fun runDynamic(args: List<String>): Pair<Int, List<String>> {
                            val errors = mutableListOf<String>()
                            val code = dispatchCliWithToolRpc(
                                arguments = args,
                                output = { msg, err ->
                                    assertTrue(err, "Expected stderr for $args: $msg")
                                    errors += msg
                                },
                                resolveBackend = { config },
                                mcpConnectTimeout = 120.milliseconds,
                                openServices = { _, use -> use(mcpServices) },
                            ) { _, _ -> error("Unexpected leaf execution for $args") }
                            return code to errors
                        }

                        // 2. Cold start: both transient states are observed before the catalog is ready.
                        val stdout = mutableListOf<String>()
                        val readyCode = dispatchCliWithToolRpc(
                            arguments = listOf("chrome-devtools", "list_pages"),
                            output = { msg, err ->
                                assertFalse(err, msg)
                                stdout += msg
                            },
                            resolveBackend = { config },
                            mcpConnectTimeout = 2.seconds,
                            openServices = { _, use -> use(mcpServices) },
                        ) { leaf, invokeTool ->
                            invokeTool(assertIs<KodexToolLeafCommand>(leaf))
                        }
                        assertEquals(0, readyCode)
                        assertContains(stdout.single(), "pages-ok")
                        assertEquals(1, flowSubscriptions)
                        assertEquals(1, catalogReads)

                        val (offlineCode, offlineErr) = runDynamic(listOf("offline-srv", "list_pages"))
                        assertEquals(1, offlineCode)
                        assertContains(offlineErr.single(), "stdio environment 'dev' is offline")
                        assertContains(offlineErr.single(), "kodex daemon run")
                        val (unsupportedCode, unsupportedErr) = runDynamic(listOf("unsupported-srv", "list_pages"))
                        assertEquals(1, unsupportedCode)
                        assertContains(unsupportedErr.single(), "stdio environment 'dev' does not support stdio MCP")
                        assertContains(unsupportedErr.single(), "Upgrade its daemon")
                        assertEquals(1, flowSubscriptions, "Environment failures must not subscribe")
                        assertEquals(1, catalogReads, "Environment failures must not try a stale catalog")

                        // 3. Unconfigured server lists available servers and never reports extra arguments.
                        val (missingCode, missingErr) = runDynamic(listOf("unknown-srv", "ping"))
                        assertEquals(1, missingCode)
                        assertContains(missingErr.single(), "MCP server 'unknown-srv' is not configured")
                        assertContains(missingErr.single(), "chrome-devtools")

                        // 4. Disabled server hints `kodex mcp enable`.
                        val (disabledCode, disabledErr) = runDynamic(listOf("disabled-srv", "ping"))
                        assertEquals(1, disabledCode)
                        assertContains(disabledErr.single(), "disabled")
                        assertContains(disabledErr.single(), "kodex mcp enable disabled-srv")

                        // 5. Failed server includes reason and hints reconnect.
                        val (failedCode, failedErr) = runDynamic(listOf("failed-srv", "ping"))
                        assertEquals(1, failedCode)
                        assertContains(failedErr.single(), "failed to connect")
                        assertContains(failedErr.single(), "Transport")
                        assertContains(failedErr.single(), "kodex mcp reconnect failed-srv")

                        // 6. Auth-blocked server explains authentication requirement.
                        val (oauthCode, oauthErr) = runDynamic(listOf("oauth-srv", "ping"))
                        assertEquals(1, oauthCode)
                        assertContains(oauthErr.single(), "requires authentication")
                        assertContains(oauthErr.single(), "login required")

                        // 7. Timed-out Connecting server explains it is still connecting.
                        val (stuckCode, stuckErr) = runDynamic(listOf("stuck-srv", "ping"))
                        assertEquals(1, stuckCode)
                        assertContains(stuckErr.single(), "still connecting")
                        val (initializingCode, initializingErr) = runDynamic(listOf("initializing-srv", "ping"))
                        assertEquals(1, initializingCode)
                        assertContains(initializingErr.single(), "still initializing on stdio environment 'dev'")
                        assertContains(initializingErr.single(), "did not become ready within")
                        assertEquals(3, flowSubscriptions, "Both stuck transient states must subscribe")

                        // 8. Healthy server with 0 tools explains it publishes no tools.
                        val (emptyCode, emptyErr) = runDynamic(listOf("empty-srv", "ping"))
                        assertEquals(1, emptyCode)
                        assertContains(emptyErr.single(), "publishes no tools")
                    }
                }
            }
        } finally {
            suspend fun removeTree(path: Path) {
                val meta = SystemCoroutineFileSystem.metadataOrNull(path) ?: return
                if (meta.isDirectory) SystemCoroutineFileSystem.list(path).forEach { removeTree(it) }
                SystemCoroutineFileSystem.delete(path, mustExist = false)
            }
            removeTree(root)
        }
    }

    test("search and image run globally without an Agent and preserve explicit and inherited targets") {
        val home = Path(SystemTemporaryDirectory, "kodex-cli-global-tools-${Random.nextLong().toULong()}")
        try {
            withFakeBackendServices(home = home) { backend ->
                withInMemoryRpc(backend::register) { raw ->
                    val base = RpcServices(RestoringRpcClient(raw)).asFrontendBusiness()
                    val calls = mutableListOf<String>()
                    val services = object : FrontendBusiness by base {
                        override val global = object : GlobalBusiness by base.global {
                            override suspend fun runGlobalWebSearch(commands: SearchCommands): SearchResponse {
                                calls += "global search"
                                return SearchResponse(output = "result for ${commands.searchQuery?.single()?.q}")
                            }

                            override suspend fun generateGlobalImage(arguments: ImageGenToolArguments): GeneratedImagePayload {
                                assertEquals("landscape", arguments.prompt)
                                calls += "global image"
                                return GeneratedImagePayload(base64 = "AQID", mimeType = "image/png")
                            }
                        }
                        override val agent = object : AgentBusiness by base.agent {
                            override suspend fun keepAgentAlive(agentId: AgentId) {
                                calls += "activate ${agentId.value}"
                            }

                            override suspend fun runWebSearch(agentId: AgentId, commands: SearchCommands): SearchResponse {
                                calls += "search ${agentId.value}"
                                return SearchResponse(output = "agent result")
                            }

                            override suspend fun generateImage(agentId: AgentId, arguments: ImageGenToolArguments): GeneratedImagePayload {
                                calls += "image ${agentId.value}"
                                return GeneratedImagePayload(base64 = "BAUG", mimeType = "image/png")
                            }
                        }
                    }
                    suspend fun run(vararg args: String, inheritedId: String? = null): String {
                        val output = mutableListOf<String>()
                        assertEquals(0, dispatchCli(args.toList(), output = { msg, _ -> error(msg) }) { leaf ->
                            executeCliToolCommand(
                                assertIs<KodexToolLeafCommand>(leaf), services,
                                env = { key ->
                                    when (key) {
                                        KodexHomeEnvironmentVariable -> home.toString()
                                        KodexAgentIdEnvironmentVariable -> inheritedId
                                        else -> null
                                    }
                                },
                                writeStdout = output::add,
                            )
                        })
                        return output.single()
                    }
                    suspend fun checkImage(json: String, directory: String, expected: List<Byte>) {
                        val artifact = CliToolJson.decodeFromString(GeneratedImageArtifact.serializer(), json)
                        val path = Path(artifact.path)
                        assertEquals(Path(home, "media", "generated", directory), path.parent)
                        assertEquals("image/png", artifact.mimeType)
                        assertEquals(expected, SystemCoroutineFileSystem.readBytes(path, maxByteCount = 16L).toList())
                    }
                    assertEquals("result for kotlin", run("search", "-q", "kotlin"))
                    checkImage(run("image", "-p", "landscape"), "global", listOf(1, 2, 3))
                    assertEquals("agent result", run("search", "--agent", "7", "-q", "kotlin", inheritedId = "8"))
                    checkImage(run("image", "--agent", "7", "-p", "landscape", inheritedId = "8"), "7", listOf(4, 5, 6))
                    checkImage(run("image", "-p", "landscape", inheritedId = "8"), "8", listOf(4, 5, 6))
                    assertEquals(listOf("global search", "global image", "activate 7", "search 7",
                        "activate 7", "image 7", "activate 8", "image 8"), calls)
                }
            }
        } finally {
            fakeDeleteTestDirectory(home)
        }
    }

    test("flat CLI tool commands execute end-to-end against RPC services using KODEX_AGENT_ID and --agent") {
        val root = Path(SystemTemporaryDirectory, "kodex-cli-tool-e2e-${Random.nextLong()}")
        try {
            withFakeBackendServices(
                home = root,
                defaults = fakeDefaultBackendSettings(OpenAiModelId("gpt-6-astra")),
                models = listOf(
                    ModelInfo(
                        slug = OpenAiModelId("gpt-6-astra"),
                        displayName = "GPT-6-Astra",
                        contextWindow = 272_000L,
                        maxContextWindow = 872_000L,
                    ),
                    ModelInfo(
                        slug = OpenAiModelId("test-model"),
                        displayName = "Test Model",
                        contextWindow = 100_000L,
                        maxContextWindow = 100_000L,
                    ),
                ),
                search = { commands ->
                    SearchResponse(
                        encryptedOutput = "opaque-side-channel-ciphertext",
                        output = "Result for ${commands.searchQuery?.single()?.q}",
                    )
                },
            ) { backend ->
                withInMemoryRpc(backend::register) { raw ->
                    val services = RpcServices(RestoringRpcClient(raw)).asFrontendBusiness()
                    services.global.getProviderCatalogsFlow().first { catalogs -> catalogs.any { it.models.isNotEmpty() } }
                    val rootId = services.global.spawnFixtureSession(root)
                    val envMap = mapOf(
                        KodexAgentIdEnvironmentVariable to rootId.toString(),
                        KodexHomeEnvironmentVariable to root.toString(),
                    )
                    val fixedNow = Instant.parse("2099-01-01T00:00:00Z")

                    suspend fun runCli(args: List<String>, stdinText: String = ""): List<String> {
                        val stdout = mutableListOf<String>()
                        val exitCode = dispatchCli(
                            arguments = args,
                            output = { msg, _ -> error("Unexpected parser output: $msg") },
                        ) { leaf ->
                            executeCliToolCommand(
                                command = assertIs<KodexToolLeafCommand>(leaf),
                                services = services,
                                env = envMap::get,
                                readStdin = { stdinText },
                                writeStdout = stdout::add,
                                now = { fixedNow },
                            )
                        }
                        assertEquals(0, exitCode)
                        return stdout
                    }

                    suspend fun query(args: List<String>): CliOperationEnvelope =
                        CliToolJson.decodeFromString(CliOperationEnvelope.serializer(), runCli(args).single()).also {
                            assertTrue(it.ok)
                        }

                    val archived = services.global.spawnFixtureSession(root)
                    services.global.archiveSession(archived)
                    val expectedCatalog = services.global.getSessionCatalog(includeArchived = true)
                    val catalogResult = checkNotNull(query(listOf("session", "list")).result)
                    val list = CliToolJson.decodeFromJsonElement(CliSessionCatalogOutput.serializer(), catalogResult).sessions
                    val row = catalogResult.jsonObject.getValue("sessions").jsonArray.single().jsonObject
                    assertEquals(listOf(rootId), list.map { it.rootAgentId })
                    assertEquals("Session $rootId", row.getValue("name").jsonPrimitive.content)
                    assertFalse("session_id" in row)
                    assertFalse("thread_name" in row)
                    assertFalse("threadName" in row)
                    val fullList = CliToolJson.decodeFromJsonElement(
                        CliSessionCatalogOutput.serializer(),
                        checkNotNull(query(listOf("session", "list", "--include-archived")).result),
                    ).sessions
                    assertEquals(expectedCatalog.map { it.isActive to it.running }, fullList.map { it.isActive to it.running })
                    assertEquals(expectedCatalog.map { it.rootAgentId }, fullList.map { it.rootAgentId })
                    assertTrue(fullList.single { it.rootAgentId == archived }.archived)

                    val statusResult = checkNotNull(query(listOf("agent", "status", "--agent", rootId.toString())).result).jsonObject
                    val status = CliToolJson.decodeFromJsonElement(CliAgentStatusOutput.serializer(), statusResult)
                    assertEquals(rootId, status.agentId)
                    assertEquals("Session $rootId", statusResult.getValue("name").jsonPrimitive.content)
                    assertFalse("thread_name" in statusResult)
                    assertFalse("threadName" in statusResult)
                    assertEquals(OpenAiModelId("gpt-6-astra"), status.model)
                    assertEquals("2099-01-01T00:00:00Z", status.now)
                    assertEquals(258_400L, status.contextWindow?.effectiveWindowTokens)
                    assertEquals(100, status.contextWindow?.remainingPercent)

                    // 2. `kodex ask create --stdin`, `kodex ask list`, `kodex ask get 1`
                    val createdAskJson = runCli(
                        listOf("ask", "create", "--stdin"),
                        stdinText = """{"questions":[{"id":"q1","header":"Env","question":"Pick target?"}]}""",
                    ).single()
                    val createdAsk = CliToolJson.decodeFromString(AskUserEntry.serializer(), createdAskJson)
                    assertEquals(AskId(1), createdAsk.askId)
                    val askList = CliToolJson.decodeFromString(
                        ListSerializer(AskUserEntry.serializer()),
                        runCli(listOf("ask", "list")).single(),
                    )
                    assertEquals(listOf(createdAsk), askList)
                    val askSingle = CliToolJson.decodeFromString(
                        AskUserEntry.serializer(),
                        runCli(listOf("ask", "get", "1", "--agent", rootId.toString())).single(),
                    )
                    assertEquals(createdAsk, askSingle)

                    // 3. Scoped listing keeps its wire shape; global listing enriches rows and edits preserve omitted fields.
                    val createdSchedule = CliToolJson.decodeFromString(
                        ScheduleRecord.serializer(),
                        runCli(listOf("schedule", "create", "-d", "Check build", "--delay-seconds", "60")).single(),
                    )
                    assertEquals(rootId, createdSchedule.agentId)
                    assertEquals(createdSchedule.createdAt + 60.seconds, createdSchedule.triggerAt)
                    val schedules = CliToolJson.decodeFromString(
                        ListSerializer(ScheduleRecord.serializer()),
                        runCli(listOf("schedule", "list")).single(),
                    )
                    assertEquals(listOf(createdSchedule), schedules)
                    suspend fun update(vararg options: String): ScheduleRecord =
                        CliToolJson.decodeFromString(
                            ScheduleRecord.serializer(),
                            runCli(listOf("schedule", "update", createdSchedule.scheduleId.toString()) + options).single(),
                        )
                    assertEquals(createdSchedule.copy(description = "Renamed"), update("-d", "Renamed"))
                    val cron = update("--cron", "0 8 * * *", "--description", "Daily")
                    assertEquals("0 8 * * *", cron.cron)
                    assertEquals("Daily", cron.description)
                    val at = update("--at", fixedNow.toString())
                    assertEquals(cron.copy(triggerAt = fixedNow, cron = null), at)
                    val delayed = update("--delay-seconds", "20")
                    assertTrue(delayed.triggerAt > delayed.createdAt)
                    assertNull(delayed.cron)
                    assertEquals("Daily", delayed.description)
                    val foreign = services.global.createSchedule(
                        archived, ScheduleTriggerSpec.At(delayed.triggerAt + 1.seconds), "Other session",
                    )
                    val allJson = runCli(listOf("schedule", "list", "--all")).single()
                    assertTrue("\"root_agent_id\"" in allJson)
                    assertFalse("\"sessionRef\"" in allJson)
                    val all = CliToolJson.decodeFromString(ListSerializer(CliManagedScheduleEntry.serializer()), allJson)
                    assertEquals(listOf(delayed to rootId, foreign to archived), all.map { it.record to it.rootAgentId })
                    runCli(listOf("schedule", "delete", createdSchedule.scheduleId.toString()))
                    assertTrue(
                        CliToolJson.decodeFromString(
                            ListSerializer(ScheduleRecord.serializer()),
                            runCli(listOf("schedule", "list")).single(),
                        ).isEmpty(),
                    )

                    // 4. `kodex search -q kotlin`
                    assertEquals(
                        listOf("Result for kotlin"),
                        runCli(listOf("search", "-q", "kotlin")),
                    )

                    // 5. `kodex tool list`
                    val toolLines = runCli(listOf("tool", "list"))
                    assertTrue(toolLines.any { it.startsWith("kodex terminal list\t") })
                    assertTrue(toolLines.any { it.startsWith("kodex ask create\t") })
                    assertTrue(toolLines.any { it.startsWith("kodex schedule create\t") })
                    assertTrue(toolLines.any { it.startsWith("kodex schedule update\t") })
                    assertTrue(toolLines.any { it.startsWith("kodex session list\t") })
                    assertTrue(toolLines.any { it.startsWith("kodex agent status\t") })
                    assertTrue(toolLines.any { it.startsWith("kodex agent fork\t") })
                    assertTrue(toolLines.none { it.startsWith("kodex session fork\t") })
                    assertTrue(toolLines.none { it.startsWith("kodex session status\t") })
                    assertTrue(toolLines.any { it.startsWith("kodex search\t") })
                    assertTrue(toolLines.any { it.startsWith("kodex image\t") })
                    assertTrue(toolLines.any { it.startsWith("kodex mcp list\t") })
                    assertTrue(toolLines.none { it.startsWith("kodex config") })
                    assertTrue(toolLines.none { it.startsWith("kodex daemon") })
                }
            }
        } finally {
            suspend fun removeTree(path: Path) {
                val meta = SystemCoroutineFileSystem.metadataOrNull(path) ?: return
                if (meta.isDirectory) SystemCoroutineFileSystem.list(path).forEach { removeTree(it) }
                SystemCoroutineFileSystem.delete(path, mustExist = false)
            }
            removeTree(root)
        }
    }

    test("BusinessCallException translation preserves result_unknown, denied SQL, partial notice, and cache/shell errors") {
        val root = Path(SystemTemporaryDirectory, "kodex-cli-biz-errors-${Random.nextLong().toULong()}")
        try {
            withFakeBackendServices(home = root) { backend ->
                withInMemoryRpc(backend::register) { raw ->
                    val base = RpcServices(RestoringRpcClient(raw)).asFrontendBusiness()
                    val rootId = base.global.spawnFixtureSession(root)

                    fun business(
                        overrideGlobal: (GlobalBusiness) -> GlobalBusiness = { it },
                        overrideAgent: (AgentBusiness) -> AgentBusiness = { it },
                    ): FrontendBusiness = object : FrontendBusiness {
                        override val global: GlobalBusiness = overrideGlobal(base.global)
                        override val agent: AgentBusiness = overrideAgent(base.agent)
                    }

                    suspend fun runTool(
                        args: List<String>,
                        svc: FrontendBusiness,
                        stdinText: String = "",
                    ): Pair<Int, String> {
                        val out = mutableListOf<String>()
                        val exit = dispatchCli(args, { msg, _ -> error(msg) }) { leaf ->
                            executeCliToolCommand(
                                assertIs<KodexToolLeafCommand>(leaf),
                                svc,
                                readStdin = { stdinText },
                                writeStdout = out::add,
                            )
                        }
                        return exit to out.single()
                    }

                    // 1. Unconfirmed on started mutation -> result_unknown / Unknown
                    val unconfirmedSvc = business(overrideAgent = { delegate ->
                        object : AgentBusiness by delegate {
                            override suspend fun submit(
                                agentId: AgentId,
                                content: List<ContentItem>,
                                expectedInvocationId: String?,
                            ) {
                                throw BusinessCallException(BusinessCallFailure.Unconfirmed)
                            }

                            override suspend fun submitControl(
                                agentId: AgentId,
                                command: TurnControl,
                                expectedInvocationId: String?,
                            ): ControlAdmission {
                                if (command is TurnControl.Steer) {
                                    throw BusinessCallException(BusinessCallFailure.Unconfirmed)
                                }
                                return delegate.submitControl(agentId, command, expectedInvocationId)
                            }
                        }
                    })
                    val (uExit, uBody) = runTool(listOf("agent", "submit", "--agent", "$rootId", "--message", "hi"), unconfirmedSvc)
                    assertEquals(1, uExit)
                    val uError = checkNotNull(CliToolJson.decodeFromString(CliOperationEnvelope.serializer(), uBody).error)
                    assertEquals("result_unknown", uError.code)
                    assertEquals(CliOperationOutcome.Unknown, uError.outcome)

                    // 2. FORBIDDEN with NotApplied -> forbidden / Rejected
                    val forbiddenSvc = business(overrideGlobal = { delegate ->
                        object : GlobalBusiness by delegate {
                            override suspend fun archiveSession(rootAgentId: AgentId) {
                                throw BusinessCallException(
                                    BusinessCallFailure.Reported(
                                        BusinessError(BusinessErrorCode.FORBIDDEN, "req-1", BusinessEffect.NotApplied),
                                    ),
                                )
                            }
                        }
                    })
                    val (fExit, fBody) = runTool(listOf("session", "archive", "--agent", "$rootId"), forbiddenSvc)
                    assertEquals(1, fExit)
                    val fError = checkNotNull(CliToolJson.decodeFromString(CliOperationEnvelope.serializer(), fBody).error)
                    assertEquals("forbidden", fError.code)
                    assertEquals(CliOperationOutcome.Rejected, fError.outcome)

                    // 3. SUBAGENT_NOTICE_FAILED with Partial -> completion_notice_failed / Failed
                    val partialNoticeSvc = business(overrideAgent = { delegate ->
                        object : AgentBusiness by delegate {
                            override suspend fun completeAgent(agentId: AgentId, expectedInvocationId: String?) {
                                throw BusinessCallException(
                                    BusinessCallFailure.Reported(
                                        BusinessError(BusinessErrorCode.SUBAGENT_NOTICE_FAILED, "req-2", BusinessEffect.Partial),
                                    ),
                                )
                            }
                        }
                    })
                    val (pExit, pBody) = runTool(listOf("agent", "complete", "--agent", "$rootId"), partialNoticeSvc)
                    assertEquals(1, pExit)
                    val pError = checkNotNull(CliToolJson.decodeFromString(CliOperationEnvelope.serializer(), pBody).error)
                    assertEquals("completion_notice_failed", pError.code)
                    assertEquals("notify", pError.phase)
                    assertEquals(CliOperationOutcome.Failed, pError.outcome)

                    // 4. SQL FORBIDDEN and SQL_REQUIRES_OPERATOR_BEARER -> AgentSqlError.DENIED
                    for (sqlCode in listOf(BusinessErrorCode.FORBIDDEN, BusinessErrorCode.SQL_REQUIRES_OPERATOR_BEARER)) {
                        val sqlDeniedSvc = business(overrideGlobal = { delegate ->
                            object : GlobalBusiness by delegate {
                                override suspend fun queryAgentSql(sql: String): AgentSqlQueryResult {
                                    throw BusinessCallException(
                                        BusinessCallFailure.Reported(BusinessError(sqlCode, "req-sql", BusinessEffect.NotApplied)),
                                    )
                                }
                            }
                        })
                        val (sExit, sBody) = runTool(listOf("agent", "sql", "--stdin"), sqlDeniedSvc, stdinText = "SELECT 1")
                        assertEquals(1, sExit)
                        assertEquals(
                            AgentSqlError.DENIED,
                            AgentSqlResultJson.decodeFromString(AgentSqlQueryResult.serializer(), sBody).error?.code,
                        )
                    }

                    // 5. CACHE_NONCE_MISMATCH retries in withConsistentStorageSnapshot; renameSession error reports result_unknown
                    var statusReads = 0
                    val cacheMismatchSvc = business(overrideAgent = { delegate ->
                        object : AgentBusiness by delegate {
                            override suspend fun getLastCommitsIn(
                                agentId: AgentId,
                                cacheNonce: Long,
                                fromInclusive: Int,
                                toInclusive: Int,
                                types: Set<AgentCommitType>,
                                limit: Int,
                            ): List<io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit> {
                                if (statusReads++ == 0) {
                                    throw BusinessCallException(
                                        BusinessCallFailure.Reported(
                                            BusinessError(BusinessErrorCode.CACHE_NONCE_MISMATCH, "req-cache", BusinessEffect.NotApplied),
                                        ),
                                    )
                                }
                                return delegate.getLastCommitsIn(agentId, cacheNonce, fromInclusive, toInclusive, types, limit)
                            }

                            override suspend fun renameSession(agentId: AgentId, name: String) {
                                throw BusinessCallException(
                                    BusinessCallFailure.Reported(
                                        BusinessError(BusinessErrorCode.UNAVAILABLE, "req-rename", BusinessEffect.Unknown),
                                    ),
                                )
                            }
                        }
                    })
                    val (stExit, stBody) = runTool(listOf("agent", "status", "--agent", "$rootId"), cacheMismatchSvc)
                    assertEquals(0, stExit)
                    assertTrue(CliToolJson.decodeFromString(CliOperationEnvelope.serializer(), stBody).ok)
                    val (rnExit, rnBody) = runTool(listOf("session", "rename", "--agent", "$rootId", "--name", "Renamed"), cacheMismatchSvc)
                    assertEquals(1, rnExit)
                    val rnError = checkNotNull(CliToolJson.decodeFromString(CliOperationEnvelope.serializer(), rnBody).error)
                    assertEquals("result_unknown", rnError.code)
                    assertEquals("rename", rnError.phase)
                    assertEquals(CliOperationOutcome.Unknown, rnError.outcome)

                    // 6. SHELL_NOT_REGISTERED -> withTerminalRegistration error
                    val shellMissingSvc = business(overrideGlobal = { delegate ->
                        object : GlobalBusiness by delegate {
                            override suspend fun readEnvironmentTerminalOutput(
                                ref: io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef,
                                offset: ULong,
                                limit: UInt,
                            ) = throw BusinessCallException(
                                BusinessCallFailure.Reported(
                                    BusinessError(BusinessErrorCode.SHELL_NOT_REGISTERED, "req-shell", BusinessEffect.NotApplied),
                                ),
                            )
                        }
                    })
                    val shellFailure = assertFailsWith<IllegalStateException> {
                        runTool(listOf("terminal", "read", "AAAAAAAAAAAAAAAAAAAAAA"), shellMissingSvc)
                    }
                    assertContains(shellFailure.message.orEmpty(), "Shell session is no longer registered.")
                }
            }
        } finally {
            fakeDeleteTestDirectory(root)
        }
    }

    test("environment list projects operator inventory, unusable cwd reasons, and non-zero failure without empty array") {
        val home = Path(SystemTemporaryDirectory, "kodex-cli-env-list-${Random.nextLong().toULong()}")
        try {
            withFakeBackendServices(home = home) { backend ->
                fun daemon(id: String, name: String, status: EnvironmentStatus) = EnvironmentDescriptor(
                    environmentId = EnvironmentId(id),
                    displayName = name,
                    osPlatform = OsPlatform.Linux,
                    hostname = "host-$id",
                    capabilities = EnvironmentCapabilities(),
                    status = status,
                )
                var inventory = emptyList<EnvironmentDescriptor>()
                var failInventory = false
                val global = object : GlobalRpc by backend.global {
                    override suspend fun getEnvironments(): List<EnvironmentDescriptor> = inventory
                }
                withInMemoryRpc(registerServices = { registerService(GlobalRpc::class) { global } }) { raw ->
                    val base = RpcServices(RestoringRpcClient(raw)).asFrontendBusiness()
                    val services = object : FrontendBusiness {
                        override val global: GlobalBusiness = object : GlobalBusiness by base.global {
                            override suspend fun getEnvironments(): List<EnvironmentDescriptor> {
                                if (failInventory) {
                                    throw BusinessCallException(
                                        BusinessCallFailure.Reported(
                                            BusinessError(BusinessErrorCode.FORBIDDEN, "req-env-forbidden", BusinessEffect.NotApplied),
                                        ),
                                    )
                                }
                                return base.global.getEnvironments()
                            }
                        }
                        override val agent: AgentBusiness = base.agent
                    }
                    suspend fun runEnvList(captured: MutableList<Pair<Boolean, String>> = mutableListOf()): Pair<Int, List<Pair<Boolean, String>>> {
                        val exit = dispatchCliWithToolRpc(
                            arguments = listOf("environment", "list"),
                            output = { value, error -> captured += error to value },
                            resolveBackend = { CloudBackendConfig("https://cloud.example.com/kodex", "fixture-env-token") },
                            openServices = { _, use -> use(services) },
                        ) { leaf, invoke -> invoke(assertIs<EnvironmentListCommand>(leaf)) }
                        assertTrue(captured.none { "fixture-env-token" in it.second })
                        return exit to captured
                    }

                    // 1. Empty inventory outputs JSON array []
                    val (emptyExit, emptyOut) = runEnvList()
                    assertEquals(0, emptyExit)
                    val emptyStdout = emptyOut.filter { !it.first }.map { it.second }
                    assertEquals(
                        emptyList(),
                        CliToolJson.decodeFromString(ListSerializer(CliEnvironmentListRow.serializer()), emptyStdout.single()),
                    )

                    // 2. Online/Offline/Revoked + colon + duplicate + tombstone projections without ID leaks
                    inventory = listOf(
                        daemon("secret-env-win", "win11", EnvironmentStatus.Online),
                        daemon("secret-env-off", "build-box", EnvironmentStatus.Offline),
                        daemon("secret-env-colon", "corp:box", EnvironmentStatus.Online),
                        daemon("secret-env-dup-1", "DupHost", EnvironmentStatus.Online),
                        daemon("secret-env-dup-2", "DupHost", EnvironmentStatus.Offline),
                        daemon("secret-tombstone", "secret-tombstone", EnvironmentStatus.Revoked),
                    )
                    val (listExit, listOut) = runEnvList()
                    assertEquals(0, listExit)
                    val stdoutText = listOut.filter { !it.first }.joinToString("\n") { it.second }
                    assertFalse("secret-env-win" in stdoutText)
                    assertFalse("secret-env-off" in stdoutText)
                    assertFalse("secret-env-colon" in stdoutText)
                    assertFalse("secret-env-dup-1" in stdoutText)
                    assertFalse("secret-env-dup-2" in stdoutText)
                    assertFalse("secret-tombstone" in stdoutText)
                    assertEquals(
                        listOf(
                            CliEnvironmentListRow("win11", "online", null),
                            CliEnvironmentListRow("build-box", "offline", null),
                            CliEnvironmentListRow("corp:box", "online", "name_contains_colon"),
                            CliEnvironmentListRow("DupHost", "online", "ambiguous_name"),
                            CliEnvironmentListRow("DupHost", "offline", "ambiguous_name"),
                            CliEnvironmentListRow(null, "revoked", "name_unavailable"),
                        ),
                        CliToolJson.decodeFromString(ListSerializer(CliEnvironmentListRow.serializer()), stdoutText),
                    )

                    // 3. Failure (e.g. AgentCli 403 / transport error) fails non-zero and prints no [] to stdout
                    failInventory = true
                    val failedOutput = mutableListOf<Pair<Boolean, String>>()
                    val failure = assertFailsWith<BusinessCallException> { runEnvList(failedOutput) }
                    assertEquals(BusinessErrorCode.FORBIDDEN, assertIs<BusinessCallFailure.Reported>(failure.failure).error.code)
                    assertTrue(failedOutput.isEmpty())
                }
            }
        } finally {
            fakeDeleteTestDirectory(home)
        }
    }

    test("environment connect, rename, and remove enforce unique non-revoked env_name without leaking env_id") {
        val home = Path(SystemTemporaryDirectory, "kodex-cli-env-manage-${Random.nextLong().toULong()}")
        try {
            withFakeBackendServices(home = home) { backend ->
                fun daemon(id: String, name: String, status: EnvironmentStatus) = EnvironmentDescriptor(
                    environmentId = EnvironmentId(id),
                    displayName = name,
                    osPlatform = OsPlatform.Linux,
                    hostname = "host-$id",
                    capabilities = EnvironmentCapabilities(),
                    status = status,
                )
                var inventory = mutableListOf(
                    daemon("secret-id-alpha", "Alpha", EnvironmentStatus.Online),
                    daemon("secret-id-dup-1", "DupBox", EnvironmentStatus.Online),
                    daemon("secret-id-dup-2", "DupBox", EnvironmentStatus.Offline),
                    daemon("secret-id-tombstone", "secret-id-tombstone", EnvironmentStatus.Revoked),
                )
                val connectRequests = mutableListOf<EnvironmentConnectRequest>()
                val renamedCalls = mutableListOf<Pair<EnvironmentId, String>>()
                val revokedCalls = mutableListOf<EnvironmentId>()
                val global = object : GlobalRpc by backend.global {
                    override suspend fun getEnvironments(): List<EnvironmentDescriptor> = inventory.toList()
                    override suspend fun createEnvironmentConnectCommand(request: EnvironmentConnectRequest): RpcEnvironmentConnectCommand {
                        connectRequests += request
                        return RpcEnvironmentConnectCommand(
                            unixCommand = "curl -fsSL https://cloud.example.com/kodex/connect.sh | sh -s -- --token tok_once",
                            windowsCommand = "& ([scriptblock]::Create((irm 'https://cloud.example.com/kodex/connect.ps1'))) -Token 'tok_once'",
                            expiresAt = kotlin.time.Instant.fromEpochSeconds(1_800_000_000),
                            displayName = request.displayName,
                            foreground = request.foreground,
                        )
                    }

                    override suspend fun renameEnvironment(environmentId: EnvironmentId, displayName: String): EnvironmentDescriptor {
                        renamedCalls += environmentId to displayName
                        val idx = inventory.indexOfFirst { it.environmentId == environmentId }
                        val updated = inventory[idx].copy(displayName = displayName)
                        inventory[idx] = updated
                        return updated
                    }

                    override suspend fun revokeEnvironment(environmentId: EnvironmentId): Boolean {
                        revokedCalls += environmentId
                        val idx = inventory.indexOfFirst { it.environmentId == environmentId }
                        inventory[idx] = inventory[idx].copy(status = EnvironmentStatus.Revoked)
                        return true
                    }
                }
                withInMemoryRpc(registerServices = { registerService(GlobalRpc::class) { global } }) { raw ->
                    val services = RpcServices(RestoringRpcClient(raw)).asFrontendBusiness()
                    suspend fun runEnvCmd(args: List<String>, expectedExit: Int = 0): String {
                        val captured = mutableListOf<Pair<Boolean, String>>()
                        val exit = dispatchCliWithToolRpc(
                            arguments = args,
                            output = { value, error -> captured += error to value },
                            resolveBackend = { CloudBackendConfig("https://cloud.example.com/kodex", "fixture-env-token") },
                            openServices = { _, use -> use(services) },
                        ) { leaf, invoke ->
                            when (leaf) {
                                is EnvironmentConnectCommand -> invoke(leaf)
                                is EnvironmentRenameCommand -> invoke(leaf)
                                is EnvironmentRemoveCommand -> invoke(leaf)
                                else -> kotlin.test.fail("Unexpected command: $leaf")
                            }
                        }
                        assertEquals(expectedExit, exit)
                        val text = captured.joinToString("\n") { it.second }
                        assertFalse("fixture-env-token" in text)
                        assertFalse("secret-id-alpha" in text)
                        assertFalse("secret-id-dup-1" in text)
                        assertFalse("secret-id-dup-2" in text)
                        if ("secret-id-tombstone" !in args) assertFalse("secret-id-tombstone" in text)
                        return captured.single().second
                    }

                    // 1. Connect issues one-time command without env_id
                    val connectJson = CliToolJson.decodeFromString(
                        CliEnvironmentConnectOutput.serializer(),
                        runEnvCmd(listOf("environment", "connect", "--name", "My Node", "--foreground")),
                    )
                    assertEquals(EnvironmentConnectRequest(displayName = "My Node", foreground = true), connectRequests.single())
                    assertEquals("My Node", connectJson.displayName)
                    assertTrue(connectJson.foreground)
                    assertContains(connectJson.unixCommand, "connect.sh")
                    assertContains(connectJson.windowsCommand, "connect.ps1")

                    // 2. Rename rejects unknown, revoked tombstone, and ambiguous names
                    val unknownRename = checkNotNull(
                        CliToolJson.decodeFromString(
                            CliOperationEnvelope.serializer(),
                            runEnvCmd(listOf("environment", "rename", "Missing", "Beta"), expectedExit = 1),
                        ).error,
                    )
                    assertEquals("unknown_environment", unknownRename.code)
                    val tombstoneRename = checkNotNull(
                        CliToolJson.decodeFromString(
                            CliOperationEnvelope.serializer(),
                            runEnvCmd(listOf("environment", "rename", "secret-id-tombstone", "Beta"), expectedExit = 1),
                        ).error,
                    )
                    assertEquals("unknown_environment", tombstoneRename.code)
                    val dupRename = checkNotNull(
                        CliToolJson.decodeFromString(
                            CliOperationEnvelope.serializer(),
                            runEnvCmd(listOf("environment", "rename", "DupBox", "Beta"), expectedExit = 1),
                        ).error,
                    )
                    assertEquals("ambiguous_environment", dupRename.code)

                    // 3. Rename unique active environment succeeds
                    val renameOut = CliToolJson.decodeFromString(
                        CliEnvironmentRenameOutput.serializer(),
                        runEnvCmd(listOf("environment", "rename", "Alpha", "Beta")),
                    )
                    assertEquals(listOf(EnvironmentId("secret-id-alpha") to "Beta"), renamedCalls)
                    assertEquals("Beta", renameOut.envName)
                    assertEquals("online", renameOut.status)

                    // 4. Remove rejects ambiguous and unknown, succeeds on Beta
                    val dupRemove = checkNotNull(
                        CliToolJson.decodeFromString(
                            CliOperationEnvelope.serializer(),
                            runEnvCmd(listOf("environment", "remove", "DupBox"), expectedExit = 1),
                        ).error,
                    )
                    assertEquals("ambiguous_environment", dupRemove.code)
                    val removeOut = CliToolJson.decodeFromString(
                        CliEnvironmentRemoveOutput.serializer(),
                        runEnvCmd(listOf("environment", "remove", "Beta")),
                    )
                    assertEquals(listOf(EnvironmentId("secret-id-alpha")), revokedCalls)
                    assertEquals("Beta", removeOut.envName)
                    assertTrue(removeOut.removed)
                }
            }
        } finally {
            fakeDeleteTestDirectory(home)
        }
    }

    test("agent spawn resolves a cross-environment cwd and folds partial ACP options from its caller") {
        val home = Path(SystemTemporaryDirectory, "kodex-cli-agent-spawn-${Random.nextLong().toULong()}")
        try {
            withFakeBackendServices(home = home) { backend ->
                val cwd = AgentCwd(FakeDaemonId, home.toString())
                val caller = assertIs<SessionSpawnResult.Created>(backend.global.spawnSession(SessionSpawnRequest(cwd = cwd)))
                val profile = backend.global.upsertAcpClientConfig(
                    null, "Caller ACP", FakeDaemonId, "acp-fixture", emptyList(), emptyMap(),
                )
                val acp = AgentProviderConfig.Acp(profile.id, mapOf("mode" to "old", "model" to "keep"))
                val acpCaller = assertIs<SessionSpawnResult.Created>(
                    backend.global.spawnSession(SessionSpawnRequest(cwd = cwd, providerConfig = acp)),
                )
                var getEnvironmentsCalls = 0
                val requests = mutableListOf<SubagentSpawnRequest>()
                var reply: SubagentSpawnResult = SubagentSpawnResult.Created(
                    rootAgentId = caller.rootAgentId,
                    parentAgentId = caller.rootAgentId,
                    agentId = AgentId(88),
                )
                val global = object : GlobalRpc by backend.global {
                    override suspend fun getEnvironments(): List<EnvironmentDescriptor> {
                        getEnvironmentsCalls++
                        return backend.global.getEnvironments() + EnvironmentDescriptor(
                            EnvironmentId("windows-id"), "win11", OsPlatform.Windows, "fixture-windows",
                            EnvironmentCapabilities(), status = EnvironmentStatus.Online,
                        )
                    }
                }
                val runtime = object : AgentRuntimeRpc by backend.runtime {
                    override suspend fun spawnSubagent(request: SubagentSpawnRequest): SubagentSpawnResult {
                        requests += request
                        return reply
                    }
                }
                withInMemoryRpc(
                    registerServices = {
                        registerService(GlobalRpc::class) { global }
                        registerService(AgentRuntimeRpc::class) { runtime }
                    },
                ) { raw ->
                    val services = RpcServices(RestoringRpcClient(raw)).asFrontendBusiness()
                    suspend fun spawnAgent(
                        vararg args: String, expectedExit: Int = 0, source: SessionSpawnResult.Created = caller,
                    ): CliOperationEnvelope {
                        val callerEnv = mapOf(
                            KodexAgentIdEnvironmentVariable to source.rootAgentId.toString(),
                            KodexInvocationIdEnvironmentVariable to source.invocationId,
                        )
                        val stdout = mutableListOf<String>()
                        val exit = dispatchCli(listOf("agent", "spawn") + args, { diagnostic, _ -> error(diagnostic) }) { leaf ->
                            executeCliToolCommand(
                                command = assertIs<AgentSpawnCommand>(leaf),
                                services = services,
                                env = callerEnv::get,
                                readStdin = { "hello" },
                                writeStdout = stdout::add,
                            )
                        }
                        assertEquals(expectedExit, exit, stdout.toString())
                        return CliToolJson.decodeFromString(CliOperationEnvelope.serializer(), stdout.single())
                    }

                    val okEnvelope = spawnAgent("--name", "worker", "--cwd", "win11:C:\\repo with space:v1 ", "--stdin")
                    assertTrue(okEnvelope.ok)
                    assertEquals(1, getEnvironmentsCalls)
                    assertEquals(
                        SubagentSpawnRequest(
                            source = SessionSpawnSource(caller.rootAgentId, caller.invocationId),
                            message = "hello",
                            name = "worker",
                            cwd = AgentCwd("windows-id", "C:\\repo with space:v1 "),
                        ),
                        requests.single(),
                    )

                    assertTrue(spawnAgent("--name", "worker", "--acp-config", "mode=review", "--stdin", source = acpCaller).ok)
                    assertEquals(acp.copy(configOverrides = acp.configOverrides + ("mode" to "review")), requests.last().providerConfig)
                    assertNull(requests.last().cwd)
                    assertEquals(1, getEnvironmentsCalls)

                    reply = SubagentSpawnResult.Rejected(SubagentSpawnRejection.InvalidDirectory)
                    val rejected = checkNotNull(
                        spawnAgent("--name", "worker", "--cwd", "win11:relative", "--stdin", expectedExit = 1).error,
                    )
                    assertEquals(2, getEnvironmentsCalls)
                    assertEquals("invalid_directory", rejected.code)
                    assertEquals(CliOperationOutcome.Rejected, rejected.outcome)
                }
            }
        } finally {
            fakeDeleteTestDirectory(home)
        }
    }

    test("terminal commands delegate cleanly via GlobalBusiness") {
        val home = Path(SystemTemporaryDirectory, "kodex-cli-env-term-${Random.nextLong().toULong()}")
        try {
            withFakeBackendServices(home = home) { backend ->
                val ref = io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef("AAAAAAAAAAAAAAAAAAAAAA")
                val now = kotlin.time.Instant.fromEpochMilliseconds(1_700_000_000_000L)
                val summary = io.github.stream29.kodex.rpc.models.EnvironmentTerminalSummary(
                    ref = ref, environmentId = "env-macbook", environmentName = "macbook",
                    sessionId = 7, registrationNonce = "n7", command = "echo hi", cwd = "/repo",
                    status = io.github.stream29.kodex.rpc.models.EnvironmentTerminalStatus.Running,
                    totalByteCount = 3uL, createdAt = now, updatedAt = now,
                )
                val exited = summary.copy(status = io.github.stream29.kodex.rpc.models.EnvironmentTerminalStatus.Exited, exitCode = 0, totalByteCount = 8uL)
                val killed = mutableListOf<io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef>()
                withInMemoryRpc(registerServices = { registerService(GlobalRpc::class) { backend.global } }) { raw ->
                    val base = RpcServices(RestoringRpcClient(raw)).asFrontendBusiness()
                    val services = object : FrontendBusiness {
                        override val agent: AgentBusiness = base.agent
                        override val global: GlobalBusiness = object : GlobalBusiness by base.global {
                            override suspend fun spawnEnvironmentTerminal(request: io.github.stream29.kodex.rpc.models.EnvironmentTerminalSpawnRequest) =
                                io.github.stream29.kodex.rpc.models.EnvironmentTerminalOutputResult(ref, "env-macbook", request.environmentName ?: "macbook", summary.status, output = "hi\n", nextOffset = 3uL, totalByteCount = 3uL)
                            override suspend fun listEnvironmentTerminals(environmentName: String?, agentId: io.github.stream29.kodex.agentstorage.cleanmodels.AgentId?) = listOf(summary)
                            override fun listEnvironmentTerminalsFlow(environmentName: String?, agentId: io.github.stream29.kodex.agentstorage.cleanmodels.AgentId?) =
                                kotlinx.coroutines.flow.flowOf(listOf(summary))
                            override suspend fun getEnvironmentTerminalDetails(ref: io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef) = summary
                            override suspend fun readEnvironmentTerminalOutput(ref: io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef, offset: ULong, limit: UInt) =
                                io.github.stream29.kodex.utils.shellclient.StdoutSlice("hi\ndone\n".encodeToByteArray(), byteArrayOf(), 0uL, offset, 8uL, 8uL)
                            override fun followEnvironmentTerminalOutput(ref: io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef, offset: ULong) =
                                kotlinx.coroutines.flow.flowOf(
                                    io.github.stream29.kodex.rpc.models.EnvironmentTerminalFollowChunk(ref, summary.status, null, 3uL, 3uL, 3uL, ""),
                                    io.github.stream29.kodex.rpc.models.EnvironmentTerminalFollowChunk(ref, exited.status, 0, 3uL, 8uL, 8uL, "done\n"),
                                )
                            override suspend fun writeEnvironmentTerminal(ref: io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef, request: io.github.stream29.kodex.rpc.models.EnvironmentTerminalWriteRequest) =
                                io.github.stream29.kodex.rpc.models.EnvironmentTerminalOutputResult(ref, "env-macbook", "macbook", summary.status, output = "ok\n", nextOffset = 11uL, totalByteCount = 11uL)
                            override suspend fun killEnvironmentTerminal(ref: io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef) { killed += ref }
                        }
                    }
                    suspend fun runTerm(vararg args: String): List<String> {
                        val stdout = mutableListOf<String>()
                        assertEquals(0, dispatchCli(listOf("terminal") + args, { diagnostic, _ -> error(diagnostic) }) { leaf ->
                            executeCliToolCommand(assertIs<KodexToolLeafCommand>(leaf), services, env = { null }, readStdin = { "" }, writeStdout = stdout::add)
                        })
                        return stdout
                    }
                    assertEquals(ref, CliToolJson.decodeFromString(io.github.stream29.kodex.rpc.models.EnvironmentTerminalOutputResult.serializer(), runTerm("spawn", "--env", "macbook", "--cwd", "/repo", "echo hi").single()).ref)
                    assertEquals(listOf(summary), CliToolJson.decodeFromString(ListSerializer(io.github.stream29.kodex.rpc.models.EnvironmentTerminalSummary.serializer()), runTerm("list", "--env", "macbook").single()))
                    assertEquals(summary, CliToolJson.decodeFromString(io.github.stream29.kodex.rpc.models.EnvironmentTerminalSummary.serializer(), runTerm("details", ref.value).single()))
                    assertEquals("hi\ndone\n", CliToolJson.decodeFromString(io.github.stream29.kodex.utils.shellclient.StdoutSlice.serializer(), runTerm("read", ref.value).single()).head.decodeToString())
                    assertEquals("done\n", CliToolJson.decodeFromString(io.github.stream29.kodex.rpc.models.EnvironmentTerminalFollowChunk.serializer(), runTerm("read", ref.value, "--follow", "--offset", "3").last()).text)
                    assertEquals("ok\n", CliToolJson.decodeFromString(io.github.stream29.kodex.rpc.models.EnvironmentTerminalOutputResult.serializer(), runTerm("write", ref.value, "ping\n").single()).output)
                    assertTrue(CliToolJson.decodeFromString(CliEnvironmentTerminalKillOutput.serializer(), runTerm("kill", ref.value).single()).terminated)
                    assertEquals(listOf(ref), killed)
                }
            }
        } finally {
            fakeDeleteTestDirectory(home)
        }
    }
}

private suspend fun GlobalBusiness.spawnFixtureSession(root: Path): AgentId =
    assertIs<SessionSpawnResult.Created>(
        spawnSession(SessionSpawnRequest(cwd = AgentCwd(FakeDaemonId, root.toString()))),
    ).rootAgentId
