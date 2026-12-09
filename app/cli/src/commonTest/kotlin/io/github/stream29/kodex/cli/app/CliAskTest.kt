package io.github.stream29.kodex.cli.app

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserAnswer
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.rpc.client.http.BusinessHttpClient
import io.github.stream29.kodex.rpc.client.http.httpAgentBusiness
import io.github.stream29.kodex.rpc.client.http.httpAgentPreview
import io.github.stream29.kodex.rpc.contract.http.AgentBusinessRoutes as Agent
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpRoute
import io.github.stream29.kodex.rpc.contract.http.BusinessParameters
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests
import io.github.stream29.kodex.rpc.contract.http.FrontendBusiness
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.models.AttemptRef
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject

private const val QuestionJson = """{"questions":[{"id":"q1","header":"Topic","question":"How?","isSecret":true}]}"""
private const val AnswerJson = """{"answers":{"q1":{"answers":["One","Two"]}}}"""
private val askArgs = RequestUserInputArgs(listOf(RequestUserInputQuestion("q1", "Topic", "How?", isSecret = true)))
private val askAnswer = RequestUserInputResponse(mapOf("q1" to RequestUserInputAnswer(listOf("One", "Two"))))
private val askCreatedAt = Instant.parse("2026-12-06T00:00:00Z")
private val askEntry = AskUserEntry(AskId(1), askArgs, createdAt = askCreatedAt)
private val ambientAgent = mapOf("KODEX_AGENT_ID" to " 4 ")

val cliAskTest by testSuite {
    test("create without --wait uses SteerTurn delivery and returns the receipt without awaiting") {
        val http = AskHttp()
        val created = http.runAsk("create", "--json", QuestionJson, env = ambientAgent)
        assertEquals(askEntry, CliToolJson.decodeFromJsonElement(AskUserEntry.serializer(), created))
        val target = BusinessParameters.Agent(AgentId(4))
        assertEquals<List<Triple<String, Any?, Any?>>>(
            listOf(
                Triple(Agent.keepAgentAlive.id, target, Unit),
                Triple(Agent.createAskUser.id, target, BusinessRequests.CreateAsk(askArgs, AskUserDeliveryMode.SteerTurn)),
            ),
            http.calls,
        )
    }

    test("create --wait uses SynchronousCli delivery, awaits the created ID, and prints only the answer") {
        val stdout = mutableListOf<String>()
        val http = AskHttp(beforeAnswer = { assertTrue(stdout.isEmpty(), "Wait must not print a receipt before the answer") })
        val answer = http.runAsk(
            "create", "--wait", "--stdin", "--agent", "8",
            env = ambientAgent, stdin = QuestionJson, stdout = stdout,
        )
        assertEquals(askAnswer, CliToolJson.decodeFromJsonElement(RequestUserInputResponse.serializer(), answer))
        val target = BusinessParameters.Agent(AgentId(8))
        assertEquals<List<Triple<String, Any?, Any?>>>(
            listOf(
                Triple(Agent.keepAgentAlive.id, target, Unit),
                Triple(Agent.createAskUser.id, target, BusinessRequests.CreateAsk(askArgs, AskUserDeliveryMode.SynchronousCli)),
                Triple(Agent.awaitAskUserAnswer.id, BusinessParameters.Ask(AgentId(8), AskId(1)), Unit),
            ),
            http.calls,
        )
    }

    test("list and get read only the latest AskUserSnapshot commit") {
        val http = AskHttp()
        val answered = askEntry.copy(askId = AskId(2), answer = AskUserAnswer(askAnswer, askCreatedAt))
        http.snapshot = listOf(askEntry, answered)
        val list = CliToolJson.decodeFromJsonElement(
            ListSerializer(AskUserEntry.serializer()),
            http.runAsk("list", env = ambientAgent),
        )
        assertEquals(listOf(askEntry, answered), list)
        assertEquals(answered, CliToolJson.decodeFromJsonElement(AskUserEntry.serializer(), http.runAsk("get", "2", "--agent", "4")))

        assertContains(assertFailsWith<IllegalStateException> {
            http.runAsk("get", "3", env = ambientAgent)
        }.message.orEmpty(), "not found in Agent 4")

        http.snapshot = null
        assertTrue(http.runAsk("list", env = ambientAgent).jsonArray.isEmpty())

        val query = BusinessRequests.HistoryPage(101L, 0, 12, AgentCommitType.AskUserTypes, 1)
        val lastCommitCalls = http.calls.filter { it.first == Agent.getLastCommitsIn.id }
        assertEquals(4, lastCommitCalls.size)
        assertTrue(lastCommitCalls.all { it == Triple(Agent.getLastCommitsIn.id, BusinessParameters.Agent(AgentId(4)), query) })
    }

    test("answer submits structured response for explicit --agent or ambient KODEX_AGENT_ID") {
        val http = AskHttp()
        val ambientResult = http.runAsk("answer", "1", "--stdin", env = ambientAgent, stdin = AnswerJson).jsonObject
        assertEquals(JsonPrimitive(true), ambientResult["ok"])
        assertEquals(
            CliToolJson.parseToJsonElement("""{"agent_id":4,"ask_id":1,"accepted":true}"""),
            ambientResult["result"],
        )

        val explicitResult = http.runAsk("answer", "-a", "0", "1", "--json", AnswerJson, env = ambientAgent).jsonObject
        assertEquals(JsonPrimitive(true), explicitResult["ok"])
        assertEquals(
            CliToolJson.parseToJsonElement("""{"agent_id":0,"ask_id":1,"accepted":true}"""),
            explicitResult["result"],
        )

        assertEquals<List<Triple<String, Any?, Any?>>>(
            listOf(
                Triple(Agent.keepAgentAlive.id, BusinessParameters.Agent(AgentId(4)), Unit),
                Triple(Agent.submitAskUserAnswer.id, BusinessParameters.Ask(AgentId(4), AskId(1)), BusinessRequests.SubmitAnswer(askAnswer)),
                Triple(Agent.keepAgentAlive.id, BusinessParameters.Agent(AgentId(0)), Unit),
                Triple(Agent.submitAskUserAnswer.id, BusinessParameters.Ask(AgentId(0), AskId(1)), BusinessRequests.SubmitAnswer(askAnswer)),
            ),
            http.calls,
        )
    }

    test("removed --acp-session flag, invalid --agent, and malformed --json fail before RPC") {
        val cases = listOf(
            Triple(listOf("list", "--acp-session", "7"), ambientAgent, "--acp-session"),
            Triple(listOf("create", "--acp-session", "7", "--json", QuestionJson), ambientAgent, "--acp-session"),
            Triple(listOf("create", "--agent", "-1", "--json", QuestionJson), ambientAgent, "non-negative"),
            Triple(listOf("create", "--agent", "0", "--json", "{}"), ambientAgent, "valid question JSON"),
            Triple(listOf("get", "0", "--agent", "0"), ambientAgent, "positive"),
        )
        for ((args, env, diagnostic) in cases) {
            val output = mutableListOf<String>()
            val exit = dispatchCliWithToolRpc(
                arguments = listOf("ask") + args,
                output = { message, isError ->
                    assertTrue(isError)
                    output += message
                },
                env = env::get,
                resolveBackend = { error("Invalid ask command opened backend") },
                executeLeaf = { _, _ -> error("Invalid ask command reached execution") },
            )
            assertNotEquals(0, exit, args.toString())
            assertContains(output.single(), diagnostic, ignoreCase = true)
        }
    }
}

private suspend fun AskHttp.runAsk(
    vararg args: String,
    env: Map<String, String> = emptyMap(),
    stdin: String? = null,
    stdout: MutableList<String> = mutableListOf(),
): JsonElement {
    val services = object : FrontendBusiness {
        override val agent = httpAgentBusiness(this@runAsk, httpAgentPreview(this@runAsk))
        override val global: GlobalBusiness get() = error("Ask must not use global business")
    }
    val code = dispatchCliWithToolRpc(
        arguments = listOf("ask") + args,
        output = { message, isError -> if (isError) error("Unexpected stderr: $message") else stdout += message },
        env = env::get,
        resolveBackend = { CloudBackendConfig("https://test.invalid", "fixture-token") },
        openServices = { _, use -> use(services) },
        executeTool = { command, business ->
            executeCliToolCommand(
                command, business, env::get,
                readStdin = { checkNotNull(stdin) { "Unexpected stdin read" } },
                writeStdout = { stdout += it },
                writeStderr = { error("Unexpected stderr: $it") },
            )
        },
        executeLeaf = { leaf, invokeTool -> invokeTool(assertIs<KodexToolLeafCommand>(leaf)) },
    )
    assertEquals(0, code)
    return CliToolJson.parseToJsonElement(stdout.single())
}

private class AskHttp(private val beforeAnswer: () -> Unit = {}) : BusinessHttpClient {
    val calls = mutableListOf<Triple<String, Any?, Any?>>()
    var snapshot: List<AskUserEntry>? = null

    override suspend fun <P, B, R> unary(
        route: BusinessHttpRoute<P, B, R>, parameters: P, body: B, mayRetry: () -> Boolean,
    ): R {
        calls += Triple(route.id, parameters, body)
        @Suppress("UNCHECKED_CAST")
        return when (route.id) {
            Agent.keepAgentAlive.id, Agent.submitAskUserAnswer.id -> Unit
            Agent.createAskUser.id -> AskUserEntry(
                AskId(1),
                assertIs<BusinessRequests.CreateAsk>(body).arguments,
                createdAt = askCreatedAt,
            )
            Agent.getCacheNonce.id -> 101L
            Agent.getLatestIndex.id -> 12
            Agent.getLastCommitsIn.id -> snapshot?.let {
                listOf(IndexedAgentCommit(12, AskUserSnapshot(it), askCreatedAt))
            }.orEmpty()
            else -> error("Unexpected route: ${route.id}")
        } as R
    }

    override fun <P, B, R> snapshots(route: BusinessHttpRoute<P, B, R>, parameters: P, body: B): Flow<R> = flow {
        check(route.id == Agent.awaitAskUserAnswer.id) { "Unexpected snapshot route: ${route.id}" }
        calls += Triple(route.id, parameters, body)
        beforeAnswer()
        @Suppress("UNCHECKED_CAST")
        emit(askAnswer as R)
    }

    override fun oauthAttemptStates(ref: AttemptRef) = error("Ask must not use OAuth")
    override suspend fun followText(
        start: BusinessParameters.Output, isCurrent: () -> Boolean, apply: (offset: UInt, text: String) -> Unit,
    ): Unit = error("Ask must not follow text")
}
