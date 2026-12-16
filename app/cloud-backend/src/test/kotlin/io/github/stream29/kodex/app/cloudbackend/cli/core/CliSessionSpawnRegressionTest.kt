package io.github.stream29.kodex.app.cloudbackend.cli.core

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.app.settings.contract.ProviderProtocol
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.builtInCatalog
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.inmemory.InMemoryTurnStore
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.rpc.models.SessionSpawnRequest
import io.github.stream29.kodex.rpc.models.SessionSpawnResult
import io.github.stream29.kodex.rpc.models.TurnControlAccepted
import io.github.stream29.kodex.utils.rpcexception.AgentNotActive
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

private val newRoot = AgentId(42)
private val sessionSpawn = listOf("session", "spawn")

val cliSessionSpawnRegressionTest by testSuite {
    for (inputFlag in listOf("--message", "--stdin")) {
        test("session spawn $inputFlag queues the initial message for a root with no invocation") {
            InMemoryTurnStore(nowMs = { 0L }).use { turns ->
                val engine = createCliCoreEngine(SpawnQueueBackend(turns))
                val message = "first line\nsecond line\n"
                val context = if (inputFlag == "--stdin") {
                    operatorContext(sessionSpawn + inputFlag, stdin = message)
                } else {
                    operatorContext(sessionSpawn + listOf(inputFlag, message))
                }

                val response = assertIs<CliResult.Text>(engine.execute(context))
                assertEquals(0, response.exitCode, response.body)
                val envelope = Json.parseToJsonElement(response.body).jsonObject
                assertEquals(JsonPrimitive(true), envelope["ok"])
                val receipt = envelope.getValue("result").jsonObject
                assertEquals(JsonPrimitive(newRoot.value), receipt["root_agent_id"])
                assertEquals(JsonPrimitive(true), receipt["submitted"])

                val queued = assertIs<TurnControl.Steer>(turns.listControlsWithVersion(newRoot).commands.single())
                val userMessage = assertIs<StableUserMessage>(queued.events.single())
                assertEquals(listOf(ContentItem.InputText(message)), userMessage.content)
            }
        }
    }

    for ((failure, code) in listOf(
        AgentNotFound() to "target_not_found",
        IllegalStateException("submit storage failed") to "internal",
    )) {
        test("session spawn reports the created root on $code during initial submission") {
            InMemoryTurnStore(nowMs = { 0L }).use { turns ->
                val engine = createCliCoreEngine(SpawnQueueBackend(turns, submitFailure = failure))
                val context = operatorContext(sessionSpawn + listOf("--message", "initial message"))

                val response = assertIs<CliResult.Text>(engine.execute(context))
                assertEquals(1, response.exitCode, response.body)
                val envelope = Json.parseToJsonElement(response.body).jsonObject
                assertEquals(JsonPrimitive(false), envelope["ok"])
                val error = envelope.getValue("error").jsonObject
                assertEquals(JsonPrimitive(code), error["code"])
                assertEquals(JsonPrimitive("submit"), error["phase"])
                assertEquals(JsonPrimitive(newRoot.value), error["root_agent_id"])
                assertTrue(turns.listControlsWithVersion(newRoot).commands.isEmpty())
            }
        }
    }

    test("DeepSeek spawn chooses its own defaults and rejects OpenAI aliases and incompatible efforts") {
        InMemoryTurnStore(nowMs = { 0L }).use { turns ->
            val backend = SpawnQueueBackend(turns, protocol = ProviderProtocol.DeepSeekResponses)
            val engine = createCliCoreEngine(backend)
            val command = sessionSpawn + listOf("--provider", "prov-1")
            for (effort in listOf("ultra", "persistent", "medium", "auto")) {
                val response = assertIs<CliResult.Text>(
                    engine.execute(operatorContext(command + listOf("--reasoning-effort", effort))),
                )
                assertEquals(1, response.exitCode, response.body)
                assertTrue("invalid_configuration" in response.body, response.body)
            }
            val result = assertIs<CliResult.Text>(engine.execute(operatorContext(command)))
            assertEquals(0, result.exitCode, result.body)
            assertEquals(
                AgentProviderSelection.Responses("prov-1", OpenAiModelId("deepseek-flash"), ReasoningEffort.High),
                backend.createdProvider,
            )
        }
    }

    test("session spawn and agent config set reject unsupported custom reasoning efforts while accepting auto and aliases") {
        val engine = createCliCoreEngine(FakeCliCoreBackend())
        for (command in listOf(
            sessionSpawn + listOf("--reasoning-effort", "future-mode"),
            listOf("agent", "config", "set", "--agent", "42", "--reasoning-effort", "future-mode"),
        )) {
            val response = assertIs<CliResult.Text>(engine.execute(operatorContext(command)))
            assertEquals(2, response.exitCode, response.body)
            assertTrue("Invalid --reasoning-effort 'future-mode'." in response.body, response.body)
        }
        for (effortArg in listOf("auto", "persistent", "ultra")) {
            InMemoryTurnStore(nowMs = { 0L }).use { turns ->
                val spawnEngine = createCliCoreEngine(SpawnQueueBackend(turns))
                val response = assertIs<CliResult.Text>(
                    spawnEngine.execute(operatorContext(sessionSpawn + listOf("--reasoning-effort", effortArg, "--message", "hi"))),
                )
                assertEquals(0, response.exitCode, "$effortArg: ${response.body}")
            }
        }
    }
}

private class SpawnQueueBackend(
    private val turns: InMemoryTurnStore,
    private val submitFailure: Exception? = null,
    private val protocol: ProviderProtocol = ProviderProtocol.CodexApi,
) : CliCoreBackend by FakeCliCoreBackend() {
    private var createdRoot: AgentId? = null
    var createdProvider: AgentProviderSelection? = null

    override suspend fun getProviderCatalogs() = FakeCliCoreBackend().getProviderCatalogs().map {
        it.copy(
            provider = it.provider.copy(protocol = protocol, capabilities = setOf(ProviderCapability.Llm)),
            baseModels = protocol.responsesProtocol.builtInCatalog,
        )
    }

    override suspend fun spawnSession(request: SessionSpawnRequest): SessionSpawnResult {
        check(createdRoot == null)
        createdProvider = request.providerConfig
        createdRoot = newRoot
        return SessionSpawnResult.Created(newRoot, invocationId = "", initialRevertClock = RevertClock(1L))
    }

    override suspend fun submitAgentMessage(
        agentId: AgentId,
        commandId: String,
        content: List<ContentItem>,
        expectedInvocationId: String?,
    ): TurnControlAccepted {
        check(agentId == createdRoot)
        // Inject the failure independently of the invocation guard.
        submitFailure?.let { throw it }
        // No invocation is live for this root; even an empty claim must be rejected.
        if (expectedInvocationId != null) throw AgentNotActive()
        val control = TurnControl.Steer(commandId, targetEpoch = null, events = listOf(StableUserMessage(content)))
        check(turns.enqueueControl(agentId, control).isAccepted)
        return TurnControlAccepted(commandId)
    }
}
