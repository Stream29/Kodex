package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.openai.client.contract.OpenAiModelCatalogFetchResult
import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.agentcontext.contract.RemoteContextScan
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTurnAborted
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentStorage
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.clientagent.DefaultClientAgentExecutor
import io.github.stream29.kodex.openai.BuiltInModelCatalog
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.ModelsResponse
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef
import io.github.stream29.kodex.rpc.models.TerminalLifecycle
import io.github.stream29.kodex.utils.shellclient.renderedBytes
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalWriteRequest
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalOutput
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalToolException
import io.github.stream29.kodex.tool.spawnterminal.TerminalExecutionStatus
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.Path
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds

val cloudMissingWorkingDirectoryTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("normal turns and terminal controls survive removal, then recover and accept only a valid switch") {
        val stack = ManagedTwoPieceStack.fromEnvironment()
        val root = Files.createTempDirectory("kodex-cwd-disappears-").toFile().canonicalFile
        val workspace = File(root, "workspace").apply { check(mkdir()) }
        val user = File(root, "user").apply { check(mkdir()) }
        val alternate = File(root, "alternate").apply { check(mkdir()) }
        val gitRoot = File(root, ".git").apply { check(mkdir()) }
        val userRules = File(user, "AGENTS.md").apply { writeText("independent-user-rules") }
        val originalRules = File(workspace, "AGENTS.md").apply { writeText("original-project-rules") }
        val alternateRules = File(alternate, "AGENTS.md").apply { writeText("alternate-project-rules") }
        val ancestorRules = File(root, "AGENTS.md").apply { writeText("ancestor-project-rules") }
        val marker = File(alternate, "replayed")
        val prompts = Channel<String>(Channel.UNLIMITED)
        try {
            withTimeout(75.seconds) {
                withDualCloudBackend(
                    stack,
                    clientB = {
                        mockOpenAiClient {
                            fetchModelCatalog {
                                val model = BuiltInModelCatalog.first().copy(slug = OpenAiModelId("test-model"))
                                OpenAiModelCatalogFetchResult.Success(ModelsResponse(BuiltInModelCatalog + model))
                            }
                            createResponse { request ->
                                prompts.send(request.input.filterIsInstance<ResponseItem.Message>()
                                    .flatMap { it.content.filterIsInstance<ContentItem.InputText>() }
                                    .joinToString("\n") { it.text })
                                assistantFinalFlow("fixture completed")
                            }
                        }
                    },
                    daemonExecutorB = {
                        PipeShellFixtureExecutor(DefaultClientAgentExecutor(
                            userContextRoots = listOf(Path(user.path)),
                            userHomeOverride = Path(user.path),
                        ))
                    },
                ) { ctx ->
                    val node = ctx.nodeB
                    val hub = node.handle.environmentHub
                    val terminals = CloudTerminalOperations(hub, checkNotNull(hub.terminalStore))
                    val bridge = CloudEnvironmentRuntimeBridge(initialHub = hub)
                    val id = createInitializedUnopenedRootAgent(ctx, workspace.path)
                    val storage = PostgresAgentStorage.open(ctx.database, id)
                    val binding = AgentCwd(TurnControlDaemonId.value, workspace.path)
                    val name = hub.listEnvironments().single { it.environmentId == TurnControlDaemonId }.displayName
                    val errors = CopyOnWriteArrayList<TurnError>()
                    val collecting = launch(start = CoroutineStart.UNDISPATCHED) {
                        node.turnStore.subscribeTurnErrors().collect { if (it.agentId == id) errors += it.error }
                    }
                    val base = "http://127.0.0.1:${node.handle.boundPort}"
                    try {
                        HttpClient(CIO).use { http ->
                            withTestBearerBusiness(base, ctx.operatorToken) { api ->
                                suspend fun turn(message: String): String {
                                    val before = storage.latestIndex()
                                    http.submitToA15(ctx, id, message)
                                    val prompt = prompts.receive()
                                    node.turnStore.subscribeTurnState(id).first { it == TurnState.NotActive }
                                    val commits = storage.getFirstCommitsIn((before + 1)..storage.latestIndex(), AgentCommitType.All)
                                        .map { it.commit }
                                    assertTrue(commits.any { it is StableAssistantMessage }, commits.toString())
                                    assertFalse(commits.any { it is StableTurnAborted }, commits.toString())
                                    return prompt
                                }
                                val first = turn("before removal")
                                assertContains(first, "independent-user-rules")
                                assertContains(first, "original-project-rules")
                                assertContains(first, "ancestor-project-rules")

                                val session = node.services.sessionRepository.open(id)
                                val exec = RemoteSpawnTerminalClient(
                                    targetProvider = {
                                        RemoteWorkspaceTarget(TurnControlDaemonId, storage.getWorkspace().path,
                                            RemoteEnvironmentExecutionGateway(hub, TurnControlDaemonId, id, invocationId = session.runtime.invocationId))
                                    },
                                    terminalStoreProvider = { hub.terminalStore },
                                )
                                exec.use {
                                    val terminal = exec.spawnTerminal(
                                        SpawnTerminalArguments(
                                            cmd = """printf 'before-removal\n'; while IFS= read -r line; do printf 'echo:%s\n' "${'$'}line"; done""",
                                            name = "keep terminal alive across removal",
                                            timeout = 0,
                                            notifyOnExit = false,
                                        ),
                                        EnvironmentTerminalRef.random(),
                                        UUID.randomUUID().toString(),
                                    ).terminalId
                                    val before = terminals.details(terminal)
                                    api.global.followEnvironmentTerminalOutput(terminal, 0uL).first { "before-removal" in it.slice.renderedBytes().decodeToString() }
                                    assertTrue(workspace.deleteRecursively())

                                    val missing = turn("after removal")
                                    assertContains(missing, "independent-user-rules")
                                    assertContains(missing, "Project context was not loaded")
                                    assertContains(missing, "does not exist or is not a directory")
                                    assertContains(missing, "$name:${workspace.path}")
                                    assertFalse("original-project-rules" in missing)
                                    assertFalse("ancestor-project-rules" in missing)
                                    assertFalse("offline or disconnected" in missing)
                                    assertEquals(binding, api.agent.currentSettings(id).cwd)

                                    suspend fun runToExit(args: SpawnTerminalArguments): SpawnTerminalOutput {
                                        val started = exec.spawnTerminal(args, EnvironmentTerminalRef.random(), UUID.randomUUID().toString())
                                        val done = started.immediateResult?.takeIf { it.status != TerminalExecutionStatus.Running }
                                        if (done != null) return done
                                        val store = checkNotNull(hub.terminalStore)
                                        store.observe(started.terminalId).first { it != null && it.lifecycle != TerminalLifecycle.Running }
                                        return checkNotNull(exec.snapshotTerminal(started.terminalId, args.maxOutputTokens, Clock.System.now(), timedOut = false))
                                    }
                                    val command = SpawnTerminalArguments(
                                        cmd = "printf replayed > '${marker.path}'",
                                        name = "must not execute",
                                        timeout = 5,
                                        notifyOnExit = false,
                                    )
                                    for (workdir in listOf(null, "child")) {
                                        val rejected = assertFailsWith<SpawnTerminalToolException> {
                                            exec.spawnTerminal(command.copy(workdir = workdir), EnvironmentTerminalRef.random(), UUID.randomUUID().toString())
                                        }
                                        assertContains(rejected.message.orEmpty(), "Command was not executed")
                                    }
                                    val override = runToExit(command.copy(cmd = "pwd", workdir = alternate.path, timeout = 0))
                                    assertEquals(0, override.exitCode)
                                    assertEquals(alternate.path, override.output.trim())
                                    val home = runToExit(command.copy(cmd = "pwd", workdir = "~", timeout = 0))
                                    assertEquals(0, home.exitCode)
                                    assertEquals(user.path, home.output.trim())
                                    assertEquals(binding, api.agent.currentSettings(id).cwd)

                                    val after = terminals.details(terminal)
                                    assertEquals(TerminalLifecycle.Running, after.lifecycle)
                                    assertEquals(before.ref, after.ref)
                                    terminals.write(null, terminal, EnvironmentTerminalWriteRequest("still-here\n"))
                                    api.global.followEnvironmentTerminalOutput(terminal, 0uL).first { "echo:still-here" in it.slice.renderedBytes().decodeToString() }
                                    val read = terminals.read(terminal, 0uL, 4096u)
                                    assertContains(read.head.decodeToString() + read.tail.decodeToString(), "echo:still-here")
                                    api.global.killEnvironmentTerminal(terminal)
                                    assertEquals(TerminalLifecycle.Killed, terminals.details(terminal).lifecycle)

                                    assertTrue(workspace.mkdir())
                                    originalRules.writeText("restored-project-rules")
                                    val recovered = turn("after recreation")
                                    assertContains(recovered, "restored-project-rules")
                                    assertFalse("Project context was not loaded" in recovered)

                                    // A normal empty scan is still successful and has no degraded projection.
                                    listOf(originalRules, userRules, ancestorRules, gitRoot).forEach { assertTrue(it.delete()) }
                                    val empty = turn("after removing only rules")
                                    assertFalse("<degraded_context>" in empty)
                                    assertEquals(emptyList(), assertIs<RemoteContextScan.Available>(
                                        bridge.provideRemoteContext(id, binding, AgentContextSourceSettings()),
                                    ).documents)
                                    userRules.writeText("x".repeat(257 * 1024))
                                    val truncated = assertIs<RemoteContextScan.Available>(
                                        bridge.provideRemoteContext(id, binding, AgentContextSourceSettings()),
                                    )
                                    assertTrue(truncated.truncated)
                                    assertTrue(truncated.documents.isEmpty(), "Oversized rules must not be partially passed to the provider")
                                    assertTrue(userRules.delete())
                                    assertIs<RemoteContextScan.Offline>(
                                        CloudEnvironmentRuntimeBridge().provideRemoteContext(id, binding, AgentContextSourceSettings()),
                                    )

                                    // Switch while the bound directory is missing again; a rejected target changes nothing.
                                    assertTrue(workspace.delete())
                                    val cli = TestCloudCliCommands(http, base, ctx.operatorToken)
                                    suspend fun configure(path: File) = cli.run(
                                        "agent", "config", "set", "--agent", id.value.toString(), "--cwd", "$name:${path.path}",
                                    )
                                    val rejectedSwitch = configure(File(root, "nonexistent"))
                                    assertEquals(1, rejectedSwitch.exitCode, rejectedSwitch.body)
                                    assertEquals(binding, api.agent.currentSettings(id).cwd)
                                    val acceptedSwitch = configure(alternate)
                                    assertEquals(202, acceptedSwitch.status.value, acceptedSwitch.body)
                                    node.turnStore.subscribeControls(id).first { it.commands.isEmpty() }
                                    node.turnStore.subscribeTurnState(id).first { it == TurnState.NotActive }
                                    assertEquals(binding.copy(path = alternate.path), api.agent.currentSettings(id).cwd)
                                    val switched = turn("after explicit switch")
                                    assertContains(switched, alternateRules.readText())
                                    assertFalse(marker.exists(), "A rejected command was replayed")
                                    assertTrue(errors.isEmpty(), errors.toString())
                                }
                            }
                        }
                    } finally {
                        collecting.cancelAndJoin()
                    }
                }
            }
        } finally {
            prompts.close()
            root.deleteRecursively()
        }
    }
}
